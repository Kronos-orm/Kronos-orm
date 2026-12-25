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

package com.kotlinorm.compiler.backend.symbols

import com.kotlinorm.compiler.backend.utils.valueParameters
import com.kotlinorm.compiler.utils.EntityNamingSymbols
import com.kotlinorm.compiler.utils.FieldClassId
import com.kotlinorm.compiler.utils.FieldFqName
import com.kotlinorm.compiler.utils.GET_SAFE_VALUE_PARAMETER_COUNT
import com.kotlinorm.compiler.utils.GetSafeValueId
import com.kotlinorm.compiler.utils.IgnoreRulesCompanionId
import com.kotlinorm.compiler.utils.JoinSourceClassId
import com.kotlinorm.compiler.utils.JoinSourceFqName
import com.kotlinorm.compiler.utils.KCascadeClassId
import com.kotlinorm.compiler.utils.KCascadeFqName
import com.kotlinorm.compiler.utils.KColumnTypeClassId
import com.kotlinorm.compiler.utils.KColumnTypeFqName
import com.kotlinorm.compiler.utils.KPojoClassId
import com.kotlinorm.compiler.utils.KPojoFqName
import com.kotlinorm.compiler.utils.KSelectableClassId
import com.kotlinorm.compiler.utils.KSelectableFqName
import com.kotlinorm.compiler.utils.KronosAtomicQueryTaskClassId
import com.kotlinorm.compiler.utils.KronosAtomicQueryTaskFqName
import com.kotlinorm.compiler.utils.KronosCommonStrategyClassId
import com.kotlinorm.compiler.utils.KronosObjectClassId
import com.kotlinorm.compiler.utils.NamingStrategyMembers
import com.kotlinorm.compiler.utils.SourceIdentityScopeClassId
import com.kotlinorm.compiler.utils.SourceIdentityScopeFqName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI

/**
 * KPojo interface symbol
 */
context(context: IrPluginContext)
val kPojoClassSymbol: IrClassSymbol
    get() = requiredClass(KPojoClassId, "KPojo interface not found: ${KPojoFqName.asString()}")

/**
 * Query-task implementation symbol used for direct compiler-generated metadata injection.
 */
context(context: IrPluginContext)
val kronosAtomicQueryTaskClassSymbol: IrClassSymbol
    get() = requiredClass(
        KronosAtomicQueryTaskClassId,
        "KronosAtomicQueryTask class not found: ${KronosAtomicQueryTaskFqName.asString()}"
    )

context(context: IrPluginContext)
val kSelectableClassSymbol: IrClassSymbol
    get() = requiredClass(KSelectableClassId, "KSelectable class not found: ${KSelectableFqName.asString()}")

context(context: IrPluginContext)
val joinSourceClassSymbol: IrClassSymbol
    get() = requiredClass(JoinSourceClassId, "JoinSource class not found: ${JoinSourceFqName.asString()}")

/**
 * Field class symbol
 */
context(context: IrPluginContext)
val fieldClassSymbol: IrClassSymbol
    get() = requiredClass(FieldClassId, "Field class not found: ${FieldFqName.asString()}")

/**
 * Field constructor symbol
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val fieldConstructorSymbol: IrConstructorSymbol
    get() = fieldClassSymbol.requiredConstructor("Field constructor not found")

/** Resolves the Core factory used to turn annotation targets into immutable field rules. */
context(context: IrPluginContext)
val ignoreRulesCompanionSymbol: IrClassSymbol
    get() = requiredClass(IgnoreRulesCompanionId, "IgnoreRules.Companion not found")

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val ignoreRulesFactorySymbol: IrSimpleFunctionSymbol
    get() = ignoreRulesCompanionSymbol.requiredFunction("fromAnnotation", "IgnoreRules.fromAnnotation not found")

context(context: IrPluginContext)
val sourceIdentityScopeSymbol: IrClassSymbol
    get() = requiredClass(
        SourceIdentityScopeClassId,
        "SourceIdentityScope object not found: ${SourceIdentityScopeFqName.asString()}"
    )

@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val sourceIdentityResolveTableNameSymbol: IrSimpleFunctionSymbol
    get() = sourceIdentityScopeSymbol.requiredFunction(
        "resolveTableName",
        "SourceIdentityScope.resolveTableName method not found"
    )

/**
 * KCascade class symbol
 */
context(context: IrPluginContext)
val kCascadeClassSymbol: IrClassSymbol
    get() = requiredClass(KCascadeClassId, "KCascade class not found: ${KCascadeFqName.asString()}")

/**
 * KCascade constructor symbol
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val kCascadeConstructorSymbol: IrConstructorSymbol
    get() = kCascadeClassSymbol.requiredConstructor("KCascade constructor not found")

/**
 * KronosCommonStrategy class symbol
 */
context(context: IrPluginContext)
val kronosCommonStrategyClassSymbol: IrClassSymbol
    get() = requiredClass(KronosCommonStrategyClassId, "KronosCommonStrategy class not found")

/**
 * KronosCommonStrategy constructor symbol
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val kronosCommonStrategyConstructorSymbol: IrConstructorSymbol
    get() = kronosCommonStrategyClassSymbol.requiredConstructor("KronosCommonStrategy constructor not found")

/**
 * Kronos object symbol
 */
context(context: IrPluginContext)
val kronosObjectSymbol: IrClassSymbol
    get() = requiredClass(KronosObjectClassId, "Kronos object not found")

/** Read the global naming object before selecting the table or column rule. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val namingConfigGetterSymbol: IrSimpleFunctionSymbol
    get() = kronosObjectSymbol.owner.declarations.filterIsInstance<IrProperty>()
        .single { it.name == EntityNamingSymbols.naming }.getter!!.symbol

/** Both rules belong to KronosNamingConfig, never to the entity being initialized. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
private fun namingGetter(name: org.jetbrains.kotlin.name.Name): IrSimpleFunctionSymbol =
    requiredClass(EntityNamingSymbols.configuration, "KronosNamingConfig not found").owner.declarations
        .filterIsInstance<IrProperty>().single { it.name == name }.getter!!.symbol

context(context: IrPluginContext)
val columnNamingGetterSymbol: IrSimpleFunctionSymbol
    get() = namingGetter(NamingStrategyMembers.column)

context(context: IrPluginContext)
val tableNamingGetterSymbol: IrSimpleFunctionSymbol
    get() = namingGetter(NamingStrategyMembers.table)

/**
 * NamingStrategy.k2db function symbol
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val k2dbFunctionSymbol: IrSimpleFunctionSymbol
    get() = requiredClass(EntityNamingSymbols.contract, "NamingStrategy not found")
        .requiredFunction(NamingStrategyMembers.toDatabase.asString(), "NamingStrategy.k2db not found")

/**
 * KColumnType enum symbol
 */
context(context: IrPluginContext)
val kColumnTypeSymbol: IrClassSymbol
    get() = requiredClass(KColumnTypeClassId, "KColumnType enum not found: ${KColumnTypeFqName.asString()}")

/**
 * getSafeValue function symbol from com.kotlinorm.utils.CommonUtil
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
context(context: IrPluginContext)
val getSafeValueSymbol: IrSimpleFunctionSymbol
    get() = context.referenceFunctions(GetSafeValueId)
        .singleOrNull { it.owner.parameters.valueParameters.size == GET_SAFE_VALUE_PARAMETER_COUNT }
        ?: error("KType getSafeValue overload not found in com.kotlinorm.utils")
