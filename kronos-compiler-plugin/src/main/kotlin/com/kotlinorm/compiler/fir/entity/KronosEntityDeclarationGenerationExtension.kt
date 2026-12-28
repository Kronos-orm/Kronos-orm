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

package com.kotlinorm.compiler.fir.entity

import com.kotlinorm.compiler.fir.utils.canOwnEntityMembers
import com.kotlinorm.compiler.fir.utils.isKPojoClass
import com.kotlinorm.compiler.fir.utils.markerAnnotation
import com.kotlinorm.compiler.utils.KPojoClassId
import com.kotlinorm.compiler.utils.KPojoMembers
import com.kotlinorm.compiler.utils.KotlinxTransientClassId
import com.kotlinorm.compiler.utils.entityMetadataNames
import org.jetbrains.kotlin.GeneratedDeclarationKey
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirAnonymousObject
import org.jetbrains.kotlin.fir.declarations.FirCallableDeclaration
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirDeclaration
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.extensions.FirDeclarationGenerationExtension
import org.jetbrains.kotlin.fir.extensions.MemberGenerationContext
import org.jetbrains.kotlin.fir.plugin.createDefaultPrivateConstructor
import org.jetbrains.kotlin.fir.plugin.createMemberFunction
import org.jetbrains.kotlin.fir.plugin.createMemberProperty
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeErrorType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.fir.types.constructType
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames


internal object KronosEntityKey : GeneratedDeclarationKey()
internal object EntityDescriptorKey : GeneratedDeclarationKey()

/**
 * Expose generated KPojo members to Kotlin resolution and to the IDE.
 * Declare signatures without inspecting property initializers. For example,
 * resolving User()["id"] must not request the inferred type of User.id while
 * Kotlin is still constructing the member scope. EntityImplementationGenerator
 * supplies executable members after the compiler resolves the class.
 */
@OptIn(SymbolInternals::class, DirectDeclarationsAccess::class)
class KronosEntityDeclarationGenerationExtension(session: FirSession) : FirDeclarationGenerationExtension(session) {
    // Resolve the optional annotation once per compiler session, never across project classpaths.
    private val hasSerializationRuntime by lazy {
        session.symbolProvider.getClassLikeSymbolByClassId(KotlinxTransientClassId) != null
    }

    private val contract get() =
        (session.symbolProvider.getClassLikeSymbolByClassId(KPojoClassId) as? FirRegularClassSymbol)?.fir

    /**
     * Advertise generated members for a source entity before Kotlin looks up their signatures.
     * A user implementation of the contract takes precedence. An unrelated override
     * such as get(Int) must leave get(String) available for generation.
     */
    override fun getCallableNamesForClass(classSymbol: FirClassSymbol<*>, context: MemberGenerationContext): Set<Name> {
        val owner = (classSymbol as? FirRegularClassSymbol)?.fir ?: return emptySet()
        // A generated object has no source constructor in its declared-member scope.
        if (owner.isDescriptorHolder()) return setOf(SpecialNames.INIT)
        if (!owner.canOwnEntityMembers(session) || !owner.isKPojoClass(session)) return emptySet()
        return owner.missingMemberNames()
    }

    /**
     * FIR2IR registers the primary constructor via the generated member scope.
     * Let that scope own the only constructor symbol, so body generation retrieves
     * the same symbol that primaryConstructorIfAny registered earlier.
     */
    override fun generateConstructors(context: MemberGenerationContext): List<FirConstructorSymbol> {
        val owner = context.owner as? FirRegularClassSymbol ?: return emptyList()
        if (!owner.fir.isDescriptorHolder()) return emptyList()
        return listOf(createDefaultPrivateConstructor(owner, EntityDescriptorKey).symbol)
    }

    /** The generation key distinguishes the holder from any user class with a similar name. */
    private fun FirClass.isDescriptorHolder(): Boolean =
        (origin as? FirDeclarationOrigin.Plugin)?.key === EntityDescriptorKey

    /**
     * Anonymous objects have no generatedMembers scope. Build their missing signatures
     * with the same contract symbols as named classes. The resolved class checker
     * attaches this list only after every member has an implementation.
     */
    internal fun anonymousMembers(owner: FirAnonymousObject): List<FirCallableDeclaration>? {
        val result = mutableListOf<FirCallableDeclaration>()
        for (name in owner.missingMemberNames()) {
            // An incomplete contract must not leave a partially implemented object.
            val member = if (name in KPojoMembers.methods) {
                entityFunction(owner.symbol, name)
            } else {
                entityProperty(owner.symbol, name)
            }
            result += member ?: return null
        }
        return result
    }

    /** Inspect only source declarations. Querying the generated scope here would re-enter this extension. */
    private fun FirClass.missingMemberNames(): Set<Name> {
        val names = (KPojoMembers.methods + entityMetadataNames).toMutableSet()
        for (member in declarations) member.entityOverrideName()?.let(names::remove)
        // Only specialize the same export we generate. An inherited or application
        // exporter can transform the key or omit it, even if get(name) returns a value.
        val direct = isFinalDirectEntity()
        if (KPojoMembers.toDataMap !in names || !direct) names.remove(KPojoMembers.exportValue)
        // Only use positional hints when this plugin owns the writer and column layout.
        if (!direct || KPojoMembers.set !in names || KPojoMembers.columns !in names ||
            this !is FirRegularClass || typeParameters.isNotEmpty()
        ) names.remove(KPojoMembers.setAt)
        return names
    }

    /** A direct, final KPojo cannot inherit a custom exporter or writer through another base. */
    private fun FirClass.isFinalDirectEntity(): Boolean {
        if (status.modality != Modality.FINAL) return false
        val base = superTypeRefs.singleOrNull() as? FirResolvedTypeRef ?: return false
        return (base.coneType as? ConeClassLikeType)?.lookupTag?.classId == KPojoClassId
    }

    /** Member extensions and unrelated operators do not implement a KPojo contract member. */
    private fun FirDeclaration.entityOverrideName(): Name? = when (this) {
        is FirNamedFunction -> name.takeIf { overridesEntityMethod() }
        is FirProperty -> name.takeIf { receiverParameter == null && it in entityMetadataNames }
        else -> null
    }

    /**
     * Inspect source signatures without asking the owner scope for its overrides.
     * Kotlin may request names before every type resolves. Only reject a match
     * when the arity, receiver or a resolved parameter proves it is an overload.
     */
    private fun FirNamedFunction.overridesEntityMethod(): Boolean {
        if (!status.isOverride || receiverParameter != null) return false
        val expected = KPojoMembers.parameterClassIds[name] ?: return false
        if (valueParameters.size != expected.size) return false
        // Expand aliases so an explicit get(Key) with typealias Key = String wins.
        return valueParameters.indices.all { index ->
            val ref = valueParameters[index].returnTypeRef as? FirResolvedTypeRef ?: return@all true
            val type = ref.coneType.fullyExpandedType(session)
            type is ConeErrorType || (type as? ConeClassLikeType)?.lookupTag?.classId == expected[index]
        }
    }

    override fun generateFunctions(callableId: CallableId, context: MemberGenerationContext?): List<FirNamedFunctionSymbol> {
        val owner = context?.owner ?: return emptyList()
        return listOfNotNull(entityFunction(owner, callableId.callableName)?.symbol)
    }

    /**
     * Recreate the corresponding KPojo function in the requested entity's scope.
     * Operators retain the contract's operator flag. The generic map readers need a
     * type parameter owned by the generated method so their return types bind correctly.
     */
    private fun entityFunction(owner: FirClassSymbol<*>, name: Name): FirNamedFunction? {
        if (name !in KPojoMembers.methods) return null
        val method = contract?.declarations?.filterIsInstance<FirNamedFunction>()?.singleOrNull { it.name == name }
            ?: return null
        // Map readers return the new override's type parameter. Reusing the contract symbol would
        // leave a reference to a type parameter owned by a different declaration.
        return createMemberFunction(owner, KronosEntityKey, name, returnTypeProvider = { parameters ->
            parameters.singleOrNull()?.symbol?.constructType(emptyArray(), false) ?: method.symbol.resolvedReturnType
        }) {
            modality = Modality.OPEN
            status {
                isOverride = true
                isOperator = method.status.isOperator
            }
            for (parameter in method.typeParameters) {
                typeParameter(parameter.name) {
                    bound(KPojoClassId.constructClassLikeType(emptyArray(), false))
                }
            }
            for (parameter in method.valueParameters) valueParameter(parameter.name, parameter.symbol.resolvedReturnType)
        }
    }

    override fun generateProperties(callableId: CallableId, context: MemberGenerationContext?): List<FirPropertySymbol> {
        val owner = context?.owner ?: return emptyList()
        return listOfNotNull(entityProperty(owner, callableId.callableName)?.symbol)
    }

    /**
     * Publish a mutable metadata property with the same type as the KPojo contract.
     * Concrete storage allows the entity's runtime configuration to replace the default.
     */
    private fun entityProperty(owner: FirClassSymbol<*>, name: Name): FirProperty? {
        if (name !in entityMetadataNames) return null
        val property = contract?.declarations?.filterIsInstance<FirProperty>()?.singleOrNull { it.name == name }
            ?: return null
        val metadata = createMemberProperty(
            owner, KronosEntityKey, name, property.symbol.resolvedReturnType, isVal = false, hasBackingField = true
        ) {
            modality = Modality.OPEN
            status { isOverride = true }
        }
        // Serialization discovers generated backing fields through the declared member scope.
        // Exclude only our metadata. User properties and explicit overrides retain their annotations.
        if (hasSerializationRuntime) {
            metadata.replaceAnnotations(metadata.annotations + KotlinxTransientClassId.markerAnnotation())
        }
        return metadata
    }
}
