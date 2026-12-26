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

import com.kotlinorm.compiler.backend.utils.bindDispatchReceiver
import com.kotlinorm.compiler.backend.utils.valueParameters
import com.kotlinorm.compiler.fir.entity.KronosEntityKey
import com.kotlinorm.compiler.utils.EntityStrategy
import com.kotlinorm.compiler.utils.KPojoMembers
import com.kotlinorm.compiler.utils.entityMetadataNames
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.declarations.addBackingField
import org.jetbrains.kotlin.ir.builders.declarations.addDefaultGetter
import org.jetbrains.kotlin.ir.builders.declarations.addDefaultSetter
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrExpressionBody
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.parentAsClass
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.platform.jvm.isJvm

/**
 * Fill KPojo members that have no executable declaration after FIR conversion.
 *
 * For example, a generated projection can inherit a fake KPojo.get(String)
 * override without storage access. Its generated body uses the projection's
 * fields even when the table name comes from a different source entity.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class EntityMemberGenerator(
    private val pluginContext: IrPluginContext,
    private val irClass: IrClass,
    private val metadataClass: IrClass = irClass,
    private val sourceColumns: Set<Name> = emptySet()
) {
    // Only generated result/context classes have a distinct metadata owner.
    private val projectionTypes = if (irClass !== metadataClass && pluginContext.platform?.isJvm() == true) {
        ProjectionColumnTypes(pluginContext, irClass)
    } else null

    /**
     * FIR already owns complete entity implementations. Only inspect the direct
     * declarations here, leaving method bodies, initializers and nested classes
     * to the module traversal. In particular, a method-local model must use
     * its own storage and metadata source when the module reaches it.
     */
    fun generateMissingMembers() {
        // Queue immutable projection fields separately until iteration is complete.
        for (member in irClass.declarations) {
            when (member) {
                is IrSimpleFunction -> if (member.needsEntityBody()) member.completeBody()
                is IrProperty -> if (member.name in entityMetadataNames) member.completeMetadata()
                else -> Unit
            }
        }
        projectionTypes?.publish()
    }

    /** A newly concrete override must bind its receiver to the class that owns the storage. */
    private fun IrSimpleFunction.completeBody() {
        if (isFakeOverride) {
            isFakeOverride = false
            bindDispatchReceiver(checkNotNull(irClass.thisReceiver))
        }
        body = generateBody(this)
    }

    /**
     * Preserve completed FIR bodies and all user implementations. For inherited
     * members check the KPojo signature so an unrelated operator overload keeps
     * its original implementation even if its simple name matches the contract.
     */
    private fun IrSimpleFunction.needsEntityBody(): Boolean {
        if (name !in KPojoMembers.methods || parent !== irClass || body != null) return false
        if (!isFakeOverride) return isEntityMember()
        // Optional specializations inherit virtual toDataMap() and set() contracts.
        if (name == KPojoMembers.exportValue || name == KPojoMembers.setAt) return false

        // Other inherited operators may also be named get/set. Check the KPojo parameter types
        // before replacing a fake override, or an unrelated overload could lose its implementation.
        val expected = KPojoMembers.parameterClassIds.getValue(name)
        val arguments = parameters.valueParameters
        return arguments.size == expected.size && arguments.indices.all { index ->
            arguments[index].type.classFqName == expected[index].asSingleFqName()
        }
    }

    /**
     * Supply an implementation only for generated members that do not already have a FIR body. Match
     * the entity contract member before dispatching to its backend generator.
     */
    private fun generateBody(method: IrSimpleFunction) = with(pluginContext) {
        with(DeclarationIrBuilder(pluginContext, method.symbol)) {
            when (method.name) {
                KPojoMembers.get -> createPropertyGetter(irClass, method)
                KPojoMembers.exportValue -> createPropertyGetter(irClass, method, exportedOnly = true)
                KPojoMembers.set -> createPropertySetter(irClass, method)
                KPojoMembers.setAt -> createIndexedSetterFallback(method)
                KPojoMembers.toDataMap -> createToDataMap(irClass, method)
                KPojoMembers.fromMapData -> createFromMapData(irClass, method)
                KPojoMembers.safeFromMapData -> createSafeFromMapData(irClass, method)
                else -> error("No KPojo implementation for ${method.name}")
            }
        }
    }

    /** Keep existing storage intact. Only fake overrides also need new accessors. */
    private fun IrProperty.completeMetadata() {
        if (parent !== irClass || backingField?.initializer != null) return
        when {
            isEntityMember() -> initializeMetadata()
            isFakeOverride && backingField == null -> materializeMetadata()
        }
    }

    /** A fake override has neither storage nor concrete accessors. FIR declarations already have accessors. */
    private fun IrProperty.materializeMetadata() {
        isFakeOverride = false
        initializeMetadata()
        getter = null
        setter = null
        addDefaultGetter(parentAsClass, pluginContext.irBuiltIns)
        addDefaultSetter(parentAsClass, pluginContext.irBuiltIns)
    }

    private fun IrProperty.initializeMetadata() {
        val field = backingField ?: addBackingField { type = this@initializeMetadata.getter!!.returnType }
        field.initializer = generateInitializer(this)
    }

    /**
     * Fill an uninitialized generated backing field using the member's entity metadata. Preserve
     * source and FIR-generated initializers, which already encode the property's own behavior.
     */
    private fun generateInitializer(property: IrProperty): IrExpressionBody = with(pluginContext) {
        with(DeclarationIrBuilder(pluginContext, property.symbol)) {
            when (property.name) {
                KPojoMembers.type -> createKTypeProperty(irClass, projectionTypes)
                KPojoMembers.columns -> createColumns(irClass, metadataClass, projectionTypes, sourceColumns)
                KPojoMembers.tableName -> createTableName(metadataClass)
                KPojoMembers.tableComment -> createTableComment(metadataClass)
                KPojoMembers.tableIndexes -> createTableIndexes(irClass)
                else -> createKronosSpecialField(irClass, EntityStrategy.byMember.getValue(property.name))
            }
        }
    }
}

private fun IrDeclaration.isEntityMember(): Boolean =
    (origin as? IrDeclarationOrigin.GeneratedByPlugin)?.pluginKey == KronosEntityKey
