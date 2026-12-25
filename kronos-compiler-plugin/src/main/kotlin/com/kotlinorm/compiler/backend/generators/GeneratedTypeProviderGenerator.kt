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

import com.kotlinorm.compiler.backend.resolvers.ProviderContributionResolver
import com.kotlinorm.compiler.backend.resolvers.ProviderContributions
import com.kotlinorm.compiler.backend.resolvers.factoryConstructor
import com.kotlinorm.compiler.backend.symbols.enumFactorySymbol
import com.kotlinorm.compiler.backend.symbols.generatedTypeProviderSymbol
import com.kotlinorm.compiler.backend.symbols.generatedTypeRegistrarSymbol
import com.kotlinorm.compiler.backend.symbols.kPojoFactorySymbol
import com.kotlinorm.compiler.backend.symbols.listOfFunctionSymbol
import com.kotlinorm.compiler.backend.symbols.typeOfFunctionSymbol
import com.kotlinorm.compiler.core.ErrorReporter
import com.kotlinorm.compiler.plugin.GeneratedTypeProviderConfiguration
import com.kotlinorm.compiler.utils.GeneratedFactoryPackageFqName
import com.kotlinorm.compiler.utils.GeneratedProjectionPackageFqName
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.backend.common.lower.createIrBuilder
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.impl.MutablePackageFragmentDescriptor
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.declarations.IrValueParameterBuilder
import org.jetbrains.kotlin.ir.builders.declarations.addConstructor
import org.jetbrains.kotlin.ir.builders.declarations.addFunction
import org.jetbrains.kotlin.ir.builders.declarations.addGetter
import org.jetbrains.kotlin.ir.builders.declarations.addProperty
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.declarations.buildValueParameter
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irBranch
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irDelegatingConstructorCall
import org.jetbrains.kotlin.ir.builders.irElseBranch
import org.jetbrains.kotlin.ir.builders.irEquals
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irSamConversion
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.builders.irWhen
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrEnumEntry
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.declarations.impl.IrFileImpl
import org.jetbrains.kotlin.ir.declarations.moduleDescriptor
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetEnumValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrInstanceInitializerCallImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.copyTo
import org.jetbrains.kotlin.ir.util.createThisReceiverParameter
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.file
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames

/** Names of the Core provider contract, shared by generated JVM classes and Native stubs. */
private object ProviderNames {
    val id = Name.identifier("id")
    val contributeTo = Name.identifier("contributeTo")
    val registerKPojo = Name.identifier("registerKPojo")
    val registerEnum = Name.identifier("registerEnum")
    val registerTypeInfo = Name.identifier("registerTypeInfo")
    val create = Name.identifier("create")

    val registrarParameter = Name.identifier("registrar")
    fun batch(index: Int) = Name.identifier("registerBatch$index")
}

/**
 * Both platforms register the same models, enum readers and typed query results.
 * Incremental JVM builds additionally need the use-site file to replace only the
 * affected query descriptors, even when their target classes live in dependencies.
 */
internal class GeneratedProviderRoots(
    val kPojoClasses: Collection<IrClass>,
    val enumClasses: Set<IrClass>,
    val queryTypes: Collection<IrType>,
    val queryTypesByFile: Map<IrFile, Set<IrType>>,
) {
    fun isEmpty(): Boolean = kPojoClasses.isEmpty() && enumClasses.isEmpty() && queryTypes.isEmpty()
}

/**
 * Emits public no-argument providers for a module or its incremental source fragments.
 *
 * Input:  class User(val id: Int = 0) : KPojo
 * Output (schematic):
 *
 *     override fun contributeTo(registrar: GeneratedTypeRegistrar) {
 *         registrar.registerKPojo(typeOf<User>(), ownerId, signature) { User() }
 *         registrar.registerTypeInfo(userTypeInfo)
 *     }
 *
 * FIR marks constructors and class eligibility. The IR resolver assigns ownership,
 * then this generator emits direct calls and factory bodies using the final symbols.
 *
 * The provider contributes directly callable KPojo factories, enum-name factories, and
 * compiler-generated static type descriptors. KType-based contributions are emitted in stable
 * declaration-name order, while static descriptors cover the substituted direct-supertype graph
 * reachable from locally declared KPojo property types and direct query task targets. Contributions
 * contain no reflective construction, enum lookup, or runtime supertype traversal.
 *
 * Accessible enum declarations own their factories even before a mapped use appears in another
 * source file or dependency compilation. Property discovery includes concrete nested enum leaves;
 * ignored/cascade-only properties do not add requirements, while serialized properties remain optional.
 * Direct non-serialized enum properties and statically typed enum results require metadata and
 * produce a compiler error when the generated package cannot reference the enum declaration.
 */
internal object GeneratedTypeProviderGenerator {
    // IR argument slots include the GeneratedTypeRegistrar dispatch receiver.
    private const val KPOJO_SIGNATURE_SLOT = 3
    private const val KPOJO_FACTORY_SLOT = 4
    private const val ENUM_FACTORY_SLOT = 3

    // A single generic type descriptor can emit many constructor and typeOf instructions.
    // Keep JVM methods well below the 64 KiB code limit for ordinary model graphs.
    private const val JVM_REGISTRATIONS_PER_METHOD = 16

    /**
     * Adds the configured provider class to [moduleFragment].
     *
     * @param pluginContext compiler symbols and IR factory used to construct declarations
     * @param moduleFragment module receiving the generated provider
     * @param roots discovered KPojo, enum, and direct-query metadata roots
     * @param provider validated stable provider identity and fully qualified name
     * @param useSourceFragments whether to emit one provider fragment per source file
     * @param errorReporter compiler reporter for constructibility warnings
     * @return one module provider (even when empty), or only non-empty source fragments
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    fun generate(
        pluginContext: IrPluginContext,
        moduleFragment: IrModuleFragment,
        roots: GeneratedProviderRoots,
        provider: GeneratedTypeProviderConfiguration,
        useSourceFragments: Boolean,
        errorReporter: ErrorReporter
    ): List<IrClass> {
        val first = moduleFragment.files.firstOrNull() ?: return emptyList()
        val resolver = ProviderContributionResolver(
            pluginContext, moduleFragment, roots.kPojoClasses, roots.enumClasses, errorReporter
        )
        val existing = moduleFragment.files.filter { it.packageFqName == GeneratedFactoryPackageFqName }
        if (!useSourceFragments) {
            // The build plugin writes a service entry even for a module with no entities.
            val file = existing.firstOrNull() ?: moduleFragment.newProviderFile(first)
            val contributions = resolver.forModule(roots.queryTypes)
            return listOfNotNull(generateProvider(pluginContext, file, provider, contributions, errorReporter))
        }

        // Compute the index once. Looking through every module file for each provider is quadratic.
        val bySource = existing.associateBy { it.fileEntry.name }
        val sources = moduleFragment.files.filterNot {
            it.packageFqName == GeneratedFactoryPackageFqName || it.packageFqName == GeneratedProjectionPackageFqName
        }.distinctBy { it.fileEntry.name }
        return sources.mapNotNull { source ->
            val contributions = resolver.forSource(source, roots.queryTypesByFile[source].orEmpty())
            // Empty fragments must not survive removal of the last model in a file.
            if (contributions.isEmpty()) return@mapNotNull null
            val path = source.fileEntry.name
            val file = bySource[path] ?: moduleFragment.newProviderFile(source)
            generateProvider(pluginContext, file, provider.fragmentFor(path), contributions, errorReporter)
        }
    }

    /**
     * Emit one JVM provider in its selected output file. Bind its parent and receiver before
     * constructing the methods, since generated lambdas need the final declaration owner.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun generateProvider(
        pluginContext: IrPluginContext,
        file: IrFile,
        provider: GeneratedTypeProviderConfiguration,
        contributions: ProviderContributions,
        errorReporter: ErrorReporter
    ): IrClass? {
        val providerName = provider.fqName.shortName()
        if (file.declarations.any { (it as? IrClass)?.name == providerName }) return null

        val providerClass = pluginContext.irFactory.buildClass {
            origin = IrDeclarationOrigin.DEFINED
            name = providerName
            visibility = DescriptorVisibilities.PUBLIC
            kind = ClassKind.CLASS
            modality = Modality.FINAL
        }.apply {
            parent = file
            superTypes = listOf(with(pluginContext) { generatedTypeProviderSymbol.defaultType })
            createThisReceiverParameter()
        }

        // The class is discoverable by ServiceLoader only through a public no-arg constructor.
        file.declarations += providerClass
        providerClass.addNoArgConstructor(pluginContext)
        providerClass.addIdGetter(pluginContext, provider.id)
        providerClass.addContributeFunction(pluginContext, contributions, errorReporter)
        return providerClass
    }

    /** Reuse the real source entry so incremental output cleanup can remove this class on a rename. */
    private fun IrModuleFragment.newProviderFile(source: IrFile): IrFile {
        val fragment = MutablePackageFragmentDescriptor(source.moduleDescriptor, GeneratedFactoryPackageFqName)
        return IrFileImpl(source.fileEntry, fragment, this).also { files += it }
    }

    /**
     * Implement the provider ID property as a constant getter. Link both the property and its getter
     * to their interface declarations so backend dispatch recognizes the override.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrClass.addIdGetter(pluginContext: IrPluginContext, providerId: String) {
        val providerProperty = with(pluginContext) {
            generatedTypeProviderSymbol.owner.properties.single { it.name == ProviderNames.id }
        }
        val providerGetter = providerProperty.getter!!
        val property = addProperty {
            name = providerProperty.name
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
            isVar = false
            origin = IrDeclarationOrigin.DEFINED
        }.apply {
            overriddenSymbols = listOf(providerProperty.symbol)
        }
        // Kotlin IR represents the property and the virtual getter as separate override edges.
        val getter = property.addGetter {
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
            returnType = providerGetter.returnType
            origin = IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR
        }.apply {
            parameters = listOf(this@addIdGetter.thisReceiver!!.copyTo(this, kind = IrParameterKind.DispatchReceiver))
            overriddenSymbols = listOf(providerGetter.symbol)
        }
        getter.body = pluginContext.irBuiltIns.createIrBuilder(getter.symbol).irBlockBody {
            +irReturn(irString(providerId))
        }
    }

    /**
     * Declare the provider's registration override using the interface signature. Copy the dispatch
     * receiver and create a registrar parameter owned by this generated method before constructing its
     * body.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrClass.addContributeFunction(
        pluginContext: IrPluginContext,
        contributions: ProviderContributions,
        errorReporter: ErrorReporter
    ) {
        val providerContribute = with(pluginContext) {
            generatedTypeProviderSymbol.owner.functions.single { it.name == ProviderNames.contributeTo }
        }
        val contribute = addFunction {
            name = providerContribute.name
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
            returnType = providerContribute.returnType
            origin = IrDeclarationOrigin.DEFINED
        }.apply {
            // Copy the interface parameter type without reusing its symbol in the new method.
            val registrarParameter = providerContribute.parameters.single { it.kind == IrParameterKind.Regular }
            parameters = listOf(
                this@addContributeFunction.thisReceiver!!.copyTo(this, kind = IrParameterKind.DispatchReceiver),
                pluginContext.irFactory.buildValueParameter(
                    IrValueParameterBuilder().apply {
                        name = ProviderNames.registrarParameter
                        type = registrarParameter.type
                        kind = IrParameterKind.Regular
                    },
                    this
                )
            )
            overriddenSymbols = listOf(providerContribute.symbol)
        }

        val batches = contributions.batches(JVM_REGISTRATIONS_PER_METHOD)
        if (batches.size == 1) {
            fillContributeBody(pluginContext, contribute, contributions, errorReporter)
        } else {
            addRegistrationBatches(pluginContext, contribute, batches, errorReporter)
        }
    }

    /**
     * A large module can exceed the JVM method size limit before any query runs.
     * Keep one public provider entry point and call private methods in registration order.
     * Each helper owns its parameters and lambda bodies so backend lowering never captures
     * the registrar or receiver from a different method.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrClass.addRegistrationBatches(
        context: IrPluginContext,
        entry: IrSimpleFunction,
        batches: List<ProviderContributions>,
        errorReporter: ErrorReporter
    ) {
        entry.body = context.irBuiltIns.createIrBuilder(entry.symbol).irBlockBody {
            batches.forEachIndexed { index, batch ->
                val helper = this@addRegistrationBatches.addFunction {
                    name = ProviderNames.batch(index)
                    visibility = DescriptorVisibilities.PRIVATE
                    modality = Modality.FINAL
                    returnType = entry.returnType
                    origin = IrDeclarationOrigin.DEFINED
                }
                helper.parameters = entry.parameters.map { it.copyTo(helper, kind = it.kind) }
                fillContributeBody(context, helper, batch, errorReporter)
                // Forward both the provider instance and the original registrar.
                +irCall(helper.symbol).apply {
                    entry.parameters.forEachIndexed { slot, parameter -> arguments[slot] = irGet(parameter) }
                }
            }
        }
    }

    /** Fills a source-declared Native provider so KLIB metadata owns its callable symbols. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    fun fillNativeProvider(
        context: IrPluginContext,
        module: IrModuleFragment,
        providerClass: IrClass,
        providerId: String,
        roots: GeneratedProviderRoots,
        errorReporter: ErrorReporter
    ) {
        val idGetter = providerClass.properties.single { it.name == ProviderNames.id }.getter
            ?: error("Native source provider must declare an id getter")
        idGetter.body = context.irBuiltIns.createIrBuilder(idGetter.symbol).irBlockBody {
            +irReturn(irString(providerId))
        }
        // Native owns one aggregate for the target, independent of JVM source fragments.
        val contributions = ProviderContributionResolver(
            context, module, roots.kPojoClasses, roots.enumClasses, errorReporter
        ).forModule(roots.queryTypes)
        val contribute = providerClass.declarations.filterIsInstance<IrSimpleFunction>()
            .single { it.name == ProviderNames.contributeTo }
        fillContributeBody(context, contribute, contributions, errorReporter)
    }

    /**
     * Register the factories and type descriptors owned by this contribution. Resolve usable
     * constructors first and preserve enum declaration order. Type descriptors that cannot be
     * represented statically do not get registry entries.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun fillContributeBody(
        pluginContext: IrPluginContext,
        contribute: IrSimpleFunction,
        contributions: ProviderContributions,
        errorReporter: ErrorReporter
    ) {
        contribute.body = pluginContext.irBuiltIns.createIrBuilder(contribute.symbol).irBlockBody {
            val registrar = contribute.parameters.single { it.kind == IrParameterKind.Regular }
            val methods = with(pluginContext) { generatedTypeRegistrarSymbol.owner.functions.toList() }
            val registerKPojo = methods.single { it.name == ProviderNames.registerKPojo }
            val registerEnum = methods.single { it.name == ProviderNames.registerEnum }
            val registerTypeInfo = methods.single { it.name == ProviderNames.registerTypeInfo }
            for (klass in contributions.kPojoClasses) {
                val selectedConstructor = klass.factoryConstructor(errorReporter) ?: continue
                val ownerId = klass.fqNameWhenAvailable?.asString() ?: klass.name.asString()
                +irCall(registerKPojo.symbol).apply {
                    arguments[0] = irGet(registrar)
                    arguments[1] = registrationTypeOf(pluginContext, klass)
                    arguments[2] = irString(ownerId)
                    arguments[KPOJO_SIGNATURE_SLOT] = irString(selectedConstructor.signature(klass))
                    arguments[KPOJO_FACTORY_SLOT] = buildKPojoFactory(pluginContext, contribute, selectedConstructor)
                }
            }
            // The enum name list and its factory must follow the same declaration order.
            for (enumClass in contributions.enumClasses) {
                val entries = enumClass.declarations.filterIsInstance<IrEnumEntry>()
                +irCall(registerEnum.symbol).apply {
                    arguments[0] = irGet(registrar)
                    arguments[1] = registrationTypeOf(pluginContext, enumClass)
                    arguments[2] = buildStringList(pluginContext, entries.map { it.name.asString() })
                    arguments[ENUM_FACTORY_SLOT] = buildEnumFactory(pluginContext, contribute, enumClass, entries)
                }
            }
            // Descriptors also cover query-only types with no factory in this module.
            for (metadataType in contributions.staticMetadataTypes) {
                val typeInfo = with(pluginContext) { buildStaticTypeInfo(metadataType) } ?: continue
                +irCall(registerTypeInfo.symbol).apply {
                    arguments[0] = irGet(registrar)
                    arguments[1] = typeInfo
                }
            }
        }
    }

    /** Both factory kinds register under the concrete, non-null declaring type. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrBuilderWithScope.registrationTypeOf(pluginContext: IrPluginContext, owner: IrClass): IrExpression =
        irCall(with(pluginContext) { typeOfFunctionSymbol }).apply { typeArguments[0] = owner.defaultType }

    private fun IrBuilderWithScope.buildStringList(
        pluginContext: IrPluginContext,
        values: List<String>
    ): IrExpression = irCall(with(pluginContext) { listOfFunctionSymbol }).apply {
        type = pluginContext.irBuiltIns.listClass.typeWith(pluginContext.irBuiltIns.stringType)
        typeArguments[0] = pluginContext.irBuiltIns.stringType
        arguments[0] = irVararg(pluginContext.irBuiltIns.stringType, values.map(::irString))
    }

    /** Omit optional arguments so Kotlin evaluates constructor defaults on each factory invocation. */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrBuilderWithScope.buildKPojoFactory(
        pluginContext: IrPluginContext,
        parent: IrFunction,
        constructor: IrConstructor
    ): IrExpression = buildFactory(pluginContext, parent, with(pluginContext) { kPojoFactorySymbol }) { _, _ ->
        irCall(constructor.symbol)
    }

    /**
     * Bind names to the actual enum entry symbols. Unknown names return null so Core can apply
     * its configured error policy instead of throwing inside the generated factory.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrBuilderWithScope.buildEnumFactory(
        pluginContext: IrPluginContext,
        parent: IrFunction,
        enumClass: IrClass,
        entries: List<IrEnumEntry>
    ): IrExpression = buildFactory(pluginContext, parent, with(pluginContext) { enumFactorySymbol }) { name, result ->
        // Emit a reference to each singleton, never a reflective lookup or a fresh instance.
        val branches = entries.map { entry ->
            irBranch(
                irEquals(irGet(name), irString(entry.name.asString())),
                IrGetEnumValueImpl(startOffset, endOffset, enumClass.defaultType, entry.symbol)
            )
        } + irElseBranch(irNull(result))
        irWhen(result, branches)
    }

    /**
     * Both Core factory interfaces have one create argument. Derive the lambda signature from
     * the resolved interface and bind a fresh parameter to the provider's local function.
     * Only the returned expression differs between a constructor and an enum lookup.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrBuilderWithScope.buildFactory(
        context: IrPluginContext,
        parent: IrFunction,
        factory: IrClassSymbol,
        result: IrBuilderWithScope.(IrValueParameter, IrType) -> IrExpression
    ): IrExpression = with(context) {
        val create = factory.owner.functions.single { it.name == ProviderNames.create }
        val parameter = create.parameters.single { it.kind == IrParameterKind.Regular }
        val lambda = irFactory.buildFun {
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            returnType = create.returnType
            modality = Modality.FINAL
        }.apply {
            this.parent = parent
            val argument = irFactory.buildValueParameter(
                IrValueParameterBuilder().apply {
                    name = parameter.name
                    type = parameter.type
                    kind = IrParameterKind.Regular
                }, this
            )
            parameters = listOf(argument)
            body = irBuiltIns.createIrBuilder(symbol).irBlockBody {
                +irReturn(result.invoke(this, argument, create.returnType))
            }
        }
        // The function expression and the SAM conversion must describe the same ABI.
        val functionType = irBuiltIns.functionN(1).typeWith(parameter.type, create.returnType)
        val expression = IrFunctionExpressionImpl(
            UNDEFINED_OFFSET, UNDEFINED_OFFSET, functionType, lambda, IrStatementOrigin.LAMBDA
        )
        irSamConversion(expression, factory.defaultType)
    }

    private fun IrConstructor.signature(owner: IrClass): String {
        val ownerName = owner.fqNameWhenAvailable?.asString() ?: owner.name.asString()
        val parameterTypes = parameters
            .filter { it.kind == IrParameterKind.Regular }
            .joinToString(",") { it.type.classFqName?.asString() ?: it.type.toString() }
        return "$ownerName($parameterTypes)"
    }

    /**
     * Expose the no-argument constructor expected by JVM provider discovery. Delegate to the base
     * object constructor and run the generated class's instance initialization.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrClass.addNoArgConstructor(pluginContext: IrPluginContext) {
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
