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

package com.kotlinorm.compiler.backend.generators

import com.kotlinorm.compiler.backend.symbols.requiredClass
import com.kotlinorm.compiler.backend.symbols.requiredConstructor
import com.kotlinorm.compiler.backend.symbols.requiredFunction
import com.kotlinorm.compiler.backend.utils.isColumnType
import com.kotlinorm.compiler.utils.CascadeAnnotationFqName
import com.kotlinorm.compiler.utils.GeneratedColumnTemplateId
import com.kotlinorm.compiler.utils.NewColumnsName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.hasAnnotation

/** A global rule takes the raw source class name. A fixed rule takes the final physical table name. */
internal data class ProjectionTemplate(val tableName: String, val inheritedTable: Boolean)

/**
 * Use a single template for the entire list or keep the original per-instance construction.
 * An entity-specific naming object may read mutable application state. An inherited
 * strategy is safe because Core resolves it when newColumns runs, never at class load.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(_: IrPluginContext)
internal fun IrBuilderWithScope.projectionTemplate(owner: IrClass, properties: List<IrProperty>): ProjectionTemplate? {
    if (properties.isEmpty() || properties.any { !it.canShareProjectionSeed() }) return null
    return when (val table = configuredTableName(owner)) {
        null -> ProjectionTemplate(owner.name.asString(), inheritedTable = true)
        is IrConst -> ProjectionTemplate(table.value as String, inheritedTable = false)
        else -> null
    }
}

/** Generic KType arguments and cascade arrays can be mutable even after a shallow Field.copy. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(_: IrPluginContext)
private fun IrProperty.canShareProjectionSeed(): Boolean {
    val type = backingField?.type as? IrSimpleType ?: return false
    if (type.classOrNull == null || type.arguments.isNotEmpty() || isDelegated) return false
    return !hasAnnotation(CascadeAnnotationFqName) && isColumnType()
}

/** Output names are SQL labels on every platform. Only JVM projections have a static type holder. */
internal class ProjectionColumns(val types: ProjectionColumnTypes?, val template: ProjectionTemplate?) {
    /**
     * Emit template.newColumns() for each constructed result or callback context.
     * For example, selecting userId as accountId uses the exact label accountId
     * regardless of the global column strategy. Pass no inherited column names.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    context(context: IrPluginContext, builder: IrBuilderWithScope)
    fun newColumns(fields: IrExpression): IrExpression {
        if (template == null || types == null) return fields
        val holder = requiredClass(GeneratedColumnTemplateId, "GeneratedColumnTemplate not found")
        val constructor = holder.requiredConstructor("GeneratedColumnTemplate constructor not found")
        val factory = holder.requiredFunction(NewColumnsName.asString(), "GeneratedColumnTemplate.newColumns not found")
        // The static seed list never escapes the template. Its source table may still be dynamic.
        val initializer = builder.irCall(constructor).apply {
            arguments[0] = fields
            arguments[1] = builder.irVararg(context.irBuiltIns.stringType, emptyList())
            arguments[2] = builder.irBoolean(template.inheritedTable)
        }
        return builder.irCall(factory).apply { arguments[0] = types.readTemplate(initializer) }
    }
}
