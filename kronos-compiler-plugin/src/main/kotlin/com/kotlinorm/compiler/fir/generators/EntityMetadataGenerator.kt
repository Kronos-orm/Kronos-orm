/**
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.kotlinorm.compiler.fir.generators

import com.kotlinorm.compiler.fir.resolvers.EntityStrategySelection
import com.kotlinorm.compiler.fir.resolvers.ResolvedEntity
import com.kotlinorm.compiler.fir.resolvers.resolveEntityStrategy
import com.kotlinorm.compiler.fir.resolvers.resolvedEntityIndexes
import com.kotlinorm.compiler.fir.resolvers.resolvedTableComment
import com.kotlinorm.compiler.utils.EntityStrategy
import com.kotlinorm.compiler.utils.FieldClassId
import com.kotlinorm.compiler.utils.KPojoMembers
import com.kotlinorm.compiler.utils.KTableIndexClassId
import com.kotlinorm.compiler.utils.KronosCommonStrategyClassId
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.resolve.defaultType
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.types.constructClassLikeType

/**
 * Initialize metadata once the source entity and its annotations have resolved.
 * For example, `User` uses `typeOf<User>()` and the table comment comes
 * from the declaration in the source file that owns the class.
 */
@OptIn(SymbolInternals::class)
internal fun ResolvedEntity.entityInitializer(property: FirProperty): FirExpression? {
    return when (property.name) {
        KPojoMembers.columns -> buildEntityColumnsExpression()
        KPojoMembers.tableName -> {
            val sourceTable = table ?: return null
            // Naming is configurable at runtime, including after compilation of this model.
            tableNameExpression(session, owner.classId, sourceTable.name)
        }
        KPojoMembers.tableIndexes -> buildTableIndexes(session, owner)
        // The checker has captured KDoc using the containing source file. Local
        // classes need no second lookup through a package-level classifier index.
        KPojoMembers.tableComment -> stringLiteral(declaration.resolvedTableComment())
        // defaultType retains the owner's own type parameters, including outer class parameters.
        KPojoMembers.type -> typeOfExpression(session, owner.defaultType())
        else -> EntityStrategy.byMember[property.name]?.let { entityStrategy(it) }
    }
}

/**
 * A disabled class uses an empty field. A disabled property still identifies
 * its column, so build the same Field metadata used by __columns in that case.
 * Only an entity without either override reads the runtime Kronos setting.
 */
private fun ResolvedEntity.entityStrategy(strategy: EntityStrategy): FirExpression? {
    val selection = resolveEntityStrategy(strategy.annotation) ?: return null
    // A disabled class has no selected column. A disabled property retains its field metadata.
    val field = when (selection) {
        EntityStrategySelection.Global -> return kronosPropertyAccess(session, strategy.defaultProperty)
        EntityStrategySelection.Disabled -> construct(
            session, FieldClassId, mapOf("columnName" to stringLiteral(""), "name" to stringLiteral(""))
        )
        is EntityStrategySelection.Property -> {
            val sourceTable = table ?: return null
            buildEntityFieldExpression(session, owner, selection.property, sourceTable.name)
        }
    } ?: return null
    val enabled = selection is EntityStrategySelection.Property && selection.enabled
    return construct(
        session, KronosCommonStrategyClassId, mapOf("enabled" to booleanLiteral(enabled), "field" to field)
    )
}

/**
 * Require the whole index list to be resolved before constructing any of it.
 * Keep annotation order and each index's column order intact, including for
 * composite indexes where that order affects how the database uses the index.
 */
@OptIn(SymbolInternals::class)
private fun buildTableIndexes(session: FirSession, owner: FirClassSymbol<*>): FirExpression? {
    val indexes = owner.fir.resolvedEntityIndexes(session) ?: return null
    val indexType = KTableIndexClassId.constructClassLikeType(emptyArray(), false)
    val entries = indexes.map { index ->
        construct(
            session, KTableIndexClassId, mapOf(
                "name" to stringLiteral(index.name),
                "columns" to stringArray(session, index.columns),
                "type" to stringLiteral(index.type),
                "method" to stringLiteral(index.method),
                "concurrently" to booleanLiteral(index.concurrently),
            )
        ) ?: return null
    }
    return listExpression(session, indexType, entries, mutable = true)
}
