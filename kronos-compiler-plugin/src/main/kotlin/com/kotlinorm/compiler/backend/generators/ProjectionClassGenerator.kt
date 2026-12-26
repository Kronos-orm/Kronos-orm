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

import com.kotlinorm.compiler.backend.symbols.kPojoClassSymbol
import com.kotlinorm.compiler.fir.projection.KronosProjectionGeneratedMembers
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.types.ProjectionKind
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.declarations.addBackingField
import org.jetbrains.kotlin.ir.builders.declarations.addConstructor
import org.jetbrains.kotlin.ir.builders.declarations.addDefaultGetter
import org.jetbrains.kotlin.ir.builders.declarations.addDefaultSetter
import org.jetbrains.kotlin.ir.builders.declarations.addProperty
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.irAnnotation
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irDelegatingConstructorCall
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.impl.IrInstanceInitializerCallImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeSystemContextImpl
import org.jetbrains.kotlin.ir.types.createType
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.impl.IrStarProjectionImpl
import org.jetbrains.kotlin.ir.types.impl.makeTypeProjection
import org.jetbrains.kotlin.ir.util.addFakeOverrides
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.createThisReceiverParameter
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.ClassIdBasedLocality
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.types.Variance

/**
 * Input: FIR-selected storage fields, the original table and an output file.
 * Output: a concrete KPojo class with storage, accessors and a no-arg constructor.
 * All class lookups use the source file of the DSL call for incremental dependency tracking.
 */
internal class ProjectionClassGenerator(
    private val pluginContext: IrPluginContext,
    private val sourceFile: IrFile,
) {
    /** Pair each FIR output name with the actual property emitted into this class. */
    class Materialized(val declaration: IrClass, val properties: Map<Name, IrProperty>)

    /**
     * Materialize the FIR projection model in its owning IR file. Build the class, constructor and
     * properties together so reads, writes and provider registration target a single backend
     * declaration.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    fun generate(
        declaration: IrClass,
        file: IrFile,
        members: KronosProjectionGeneratedMembers,
        metadataClass: IrClass,
    ): Materialized {
        val irClass = pluginContext.irFactory.buildClass {
            origin = IrDeclarationOrigin.DEFINED
            // Reuse the FIR2IR class header. Only its lazy members lack executable bodies.
            name = declaration.name
            visibility = declaration.visibility
            kind = declaration.kind
            modality = declaration.modality
            isData = declaration.isData
        }.apply {
            parent = file
            superTypes = listOf(with(pluginContext) { kPojoClassSymbol.defaultType })
            createThisReceiverParameter()
        }

        file.declarations += irClass
        // Index only declared projection storage. Later KPojo fake overrides are not selected fields.
        val properties = members.storage.associate { (property, sourceName) ->
            val type = property.returnTypeRef.coneType.toIrTypeOrNull()
                ?: sourcePropertyType(metadataClass, sourceName)
            property.name to irClass.addProjectionProperty(property, type)
        }
        irClass.addNoArgConstructor()
        irClass.addFakeOverrides(IrTypeSystemContextImpl(pluginContext.irBuiltIns))
        val sourceColumns = members.storage.mapNotNullTo(mutableSetOf()) {
            if (it.sourceColumn) it.sourceName else null
        }
        EntityMemberGenerator(pluginContext, irClass, metadataClass, sourceColumns).generateMissingMembers()
        // A compiled library must expose the same result/context shape as source resolution.
        // The compiler serializes the complete IR shape, including the generated KPojo members.
        pluginContext.metadataDeclarationRegistrar.registerClassAsMetadataVisible(irClass)
        return Materialized(irClass, properties)
    }

    /** A local classifier has no global symbol. Follow the original property selected by FIR. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun sourcePropertyType(metadataClass: IrClass, sourceName: Name?): IrType {
        val original = sourceName?.let { name -> metadataClass.properties.firstOrNull { it.name == name } }
        return original?.getter?.returnType ?: original?.backingField?.type ?: pluginContext.irBuiltIns.anyNType
    }

    /**
     * Create one projected field with typed backing storage and link it to the corresponding property.
     * Use the FIR-resolved storage type so Kotlin reads and model hydration agree on nullability.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrClass.addProjectionProperty(
        declaration: FirProperty,
        type: IrType,
    ): IrProperty {
        return addProperty {
            origin = IrDeclarationOrigin.DEFINED
            this.name = declaration.name
            visibility = DescriptorVisibilities.toDescriptorVisibility(declaration.status.visibility)
            modality = requireNotNull(declaration.status.modality)
            isVar = declaration.isVar
        }.also { property ->
            // ProjectionDeclarationBuilder emits only argument-free marker annotations.
            for (annotation in declaration.annotations) {
                val markerId = (annotation.annotationTypeRef.coneType as ConeClassLikeType).lookupTag.classId
                val marker = checkNotNull(referenceProjectionSourceClass(markerId))
                val builder = DeclarationIrBuilder(pluginContext, property.symbol)
                property.annotations += builder.irAnnotation(marker.owner.constructors.single().symbol)
            }
            property.addBackingField {
                this.type = type
            }
            // The FIR declaration owns the read/write contract. Only the physical symbols are new.
            declaration.getter?.let { getter ->
                property.addDefaultGetter(this, pluginContext.irBuiltIns)
                property.getter?.visibility = DescriptorVisibilities.toDescriptorVisibility(getter.status.visibility)
            }
            declaration.setter?.let { setter ->
                property.addDefaultSetter(this, pluginContext.irBuiltIns)
                property.setter?.visibility = DescriptorVisibilities.toDescriptorVisibility(setter.status.visibility)
            }
        }
    }

    /**
     * Converts the FIR-selected type to the backend type used by the materialized property.
     * This keeps a derived alias authoritative even when its logical name matches a source field.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun ConeKotlinType.toIrTypeOrNull(): IrType? {
        val classType = this as? ConeClassLikeType ?: return null
        val classSymbol = referenceProjectionSourceClass(classType.lookupTag.classId) ?: return null
        val arguments = classType.typeArguments.map { projection ->
            when (projection) {
                is ConeStarProjection -> IrStarProjectionImpl
                is ConeKotlinTypeProjection -> {
                    val type = projection.type.toIrTypeOrNull() ?: return null
                    val variance = when (projection.kind) {
                        ProjectionKind.IN -> Variance.IN_VARIANCE
                        ProjectionKind.OUT -> Variance.OUT_VARIANCE
                        else -> Variance.INVARIANT
                    }
                    makeTypeProjection(type, variance)
                }
            }
        }
        return classSymbol.createType(classType.isMarkedNullable, arguments)
    }

    /** Class-ID lookup accepts non-local IDs; record source references for incremental compilation. */
    @OptIn(ClassIdBasedLocality::class)
    fun referenceProjectionSourceClass(classId: ClassId) =
        if (classId.isLocal) null
        else pluginContext.finderForSource(sourceFile).findClass(classId)

    /**
     * Construct an empty projection instance for the generated entity factory. Delegate to the base
     * object constructor, then perform the projection's instance initialization.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrClass.addNoArgConstructor() {
        addConstructor {
            origin = IrDeclarationOrigin.DEFINED
            visibility = DescriptorVisibilities.PUBLIC
            isPrimary = true
        }.also { constructor ->
            constructor.body = DeclarationIrBuilder(pluginContext, constructor.symbol).irBlockBody {
                +irDelegatingConstructorCall(pluginContext.irBuiltIns.anyClass.owner.constructors.single())
                +IrInstanceInitializerCallImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    this@addNoArgConstructor.symbol,
                    pluginContext.irBuiltIns.unitType
                )
            }
        }
    }

}
