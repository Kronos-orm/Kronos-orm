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
import com.kotlinorm.compiler.backend.symbols.kPojoClassSymbol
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
import org.jetbrains.kotlin.ir.declarations.impl.IrFileImpl
import org.jetbrains.kotlin.ir.declarations.moduleDescriptor
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetEnumValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrInstanceInitializerCallImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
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
    val typeParameter = Name.identifier("type")
    val nameParameter = Name.identifier("name")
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
        if (moduleFragment.files.isEmpty()) return emptyList()
        val resolver = ProviderContributionResolver(
            pluginContext, moduleFragment, roots.kPojoClasses, roots.enumClasses, errorReporter
        )
        if (!useSourceFragments) {
            return listOfNotNull(
                generateProvider(
                    pluginContext = pluginContext,
                    moduleFragment = moduleFragment,
                    provider = provider,
                    contributions = resolver.forModule(roots.queryTypes),
                    sourceFile = null,
                    emitEmptyProvider = true,
                    errorReporter = errorReporter
                )
            )
        }

        // Snapshot real source files before adding generated provider files. A source fragment is
        // attached to its own file entry so Kotlin's incremental output mapping can replace or
        // remove exactly that fragment while leaving registrations from unchanged sources intact.
        val sourceFiles = moduleFragment.files
            .asSequence()
            .filterNot { file ->
                file.packageFqName == GeneratedFactoryPackageFqName ||
                    file.packageFqName == GeneratedProjectionPackageFqName
            }
            .distinctBy { it.fileEntry.name }
            .toList()
        return sourceFiles.mapNotNull { sourceFile ->
            generateProvider(
                pluginContext = pluginContext,
                moduleFragment = moduleFragment,
                provider = provider.fragmentFor(sourceFile.fileEntry.name),
                contributions = resolver.forSource(sourceFile, roots.queryTypesByFile[sourceFile].orEmpty()),
                sourceFile = sourceFile,
                emitEmptyProvider = false,
                errorReporter = errorReporter
            )
        }
    }

    /**
     * Create one provider class for the supplied output identity and contribution set. A source
     * fragment without contributions needs no class. Attach the class to its output file before
     * filling the constructor, ID and registration method.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun generateProvider(
        pluginContext: IrPluginContext,
        moduleFragment: IrModuleFragment,
        provider: GeneratedTypeProviderConfiguration,
        contributions: ProviderContributions,
        sourceFile: IrFile?,
        emitEmptyProvider: Boolean,
        errorReporter: ErrorReporter
    ): IrClass? {
        if (!emitEmptyProvider && contributions.isEmpty()) return null

        val file = createProviderFile(moduleFragment, sourceFile)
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

        file.declarations += providerClass
        providerClass.addNoArgConstructor(pluginContext)
        providerClass.addIdGetter(pluginContext, provider.id)
        providerClass.addContributeFunction(
            pluginContext,
            contributions.kPojoClasses,
            contributions.enumClasses,
            contributions.staticMetadataTypes,
            errorReporter
        )
        return providerClass
    }

    /**
     * Place the provider in the generated package using the source file entry that owns its
     * incremental output. Reuse the matching file for several contributions from that source. A
     * module-wide provider can reuse the package file regardless of source.
     */
    private fun createProviderFile(moduleFragment: IrModuleFragment, sourceFile: IrFile?): IrFile {
        if (sourceFile != null) {
            moduleFragment.files
                .firstOrNull { file ->
                    file.packageFqName == GeneratedFactoryPackageFqName &&
                        file.fileEntry.name == sourceFile.fileEntry.name
                }
                ?.let { return it }
            val packageFragment = MutablePackageFragmentDescriptor(
                sourceFile.moduleDescriptor,
                GeneratedFactoryPackageFqName
            )
            return IrFileImpl(sourceFile.fileEntry, packageFragment, moduleFragment).also { moduleFragment.files += it }
        }
        moduleFragment.files
            .firstOrNull { it.packageFqName == GeneratedFactoryPackageFqName }
            ?.let { return it }
        val sourceFile = moduleFragment.files.firstOrNull()
            ?: error("Kronos generated type provider requires at least one source file")
        val packageFragment = MutablePackageFragmentDescriptor(sourceFile.moduleDescriptor, GeneratedFactoryPackageFqName)
        return IrFileImpl(sourceFile.fileEntry, packageFragment, moduleFragment).also { moduleFragment.files += it }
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
        kPojoClasses: List<IrClass>,
        enumClasses: List<IrClass>,
        staticMetadataTypes: List<IrSimpleType>,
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

        fillContributeBody(pluginContext, contribute, kPojoClasses, enumClasses, staticMetadataTypes, errorReporter)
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
        val contribute = providerClass.declarations.filterIsInstance<org.jetbrains.kotlin.ir.declarations.IrSimpleFunction>()
            .single { it.name == ProviderNames.contributeTo }
        fillContributeBody(context, contribute, contributions.kPojoClasses, contributions.enumClasses,
            contributions.staticMetadataTypes, errorReporter)
    }

    /**
     * Register the factories and type descriptors owned by this contribution. Resolve usable
     * constructors first and preserve enum declaration order. Type descriptors that cannot be
     * represented statically do not get registry entries.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun fillContributeBody(
        pluginContext: IrPluginContext,
        contribute: org.jetbrains.kotlin.ir.declarations.IrSimpleFunction,
        kPojoClasses: List<IrClass>,
        enumClasses: List<IrClass>,
        staticMetadataTypes: List<IrSimpleType>,
        errorReporter: ErrorReporter
    ) {
        val kPojoCandidates = kPojoClasses.mapNotNull { klass ->
            klass.factoryConstructor(errorReporter)?.let { klass to it }
        }
        contribute.body = pluginContext.irBuiltIns.createIrBuilder(contribute.symbol).irBlockBody {
            val registrar = contribute.parameters.single { it.kind == IrParameterKind.Regular }
            val registerKPojo = with(pluginContext) {
                generatedTypeRegistrarSymbol.owner.functions.single { it.name == ProviderNames.registerKPojo }
            }
            val registerEnum = with(pluginContext) {
                generatedTypeRegistrarSymbol.owner.functions.single { it.name == ProviderNames.registerEnum }
            }
            val registerTypeInfo = with(pluginContext) {
                generatedTypeRegistrarSymbol.owner.functions.single { it.name == ProviderNames.registerTypeInfo }
            }
            kPojoCandidates.forEach { (klass, constructor) ->
                val ownerId = klass.fqNameWhenAvailable?.asString() ?: klass.name.asString()
                +irCall(registerKPojo.symbol).apply {
                    arguments[0] = irGet(registrar)
                    arguments[1] = irCall(with(pluginContext) { typeOfFunctionSymbol }).apply {
                        typeArguments[0] = klass.defaultType
                    }
                    arguments[2] = irString(ownerId)
                    arguments[KPOJO_SIGNATURE_SLOT] = irString(constructor.signature(klass))
                    arguments[KPOJO_FACTORY_SLOT] = buildKPojoFactory(pluginContext, contribute, constructor)
                }
            }
            enumClasses.forEach { enumClass ->
                val entries = enumClass.declarations.filterIsInstance<IrEnumEntry>()
                +irCall(registerEnum.symbol).apply {
                    arguments[0] = irGet(registrar)
                    arguments[1] = irCall(with(pluginContext) { typeOfFunctionSymbol }).apply {
                        typeArguments[0] = enumClass.defaultType
                    }
                    arguments[2] = buildStringList(pluginContext, entries.map { it.name.asString() })
                    arguments[ENUM_FACTORY_SLOT] = buildEnumFactory(pluginContext, contribute, enumClass, entries)
                }
            }
            staticMetadataTypes.forEach { type ->
                val typeInfo = with(pluginContext) { buildStaticTypeInfo(type) } ?: return@forEach
                +irCall(registerTypeInfo.symbol).apply {
                    arguments[0] = irGet(registrar)
                    arguments[1] = typeInfo
                }
            }
        }
    }

    private fun IrBuilderWithScope.buildStringList(
        pluginContext: IrPluginContext,
        values: List<String>
    ): IrExpression = irCall(with(pluginContext) { listOfFunctionSymbol }).apply {
        type = pluginContext.irBuiltIns.listClass.typeWith(pluginContext.irBuiltIns.stringType)
        typeArguments[0] = pluginContext.irBuiltIns.stringType
        arguments[0] = irVararg(pluginContext.irBuiltIns.stringType, values.map(::irString))
    }

    /**
     * Build the factory closure using the selected constructor. Match the runtime factory interface
     * and let a constructor with default arguments initialize the model itself on each invocation.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrBuilderWithScope.buildKPojoFactory(
        pluginContext: IrPluginContext,
        parent: IrFunction,
        constructor: IrConstructor
    ): IrExpression = with(pluginContext) {
        val factoryCreate = kPojoFactorySymbol.owner.functions.single { it.name == ProviderNames.create }
        val typeParameter = factoryCreate.parameters.single { it.kind == IrParameterKind.Regular }
        val lambda = irFactory.buildFun {
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            returnType = kPojoClassSymbol.defaultType
            modality = Modality.FINAL
        }.apply {
            this.parent = parent
            parameters = parameters + irFactory.buildValueParameter(
                IrValueParameterBuilder().apply {
                    name = ProviderNames.typeParameter
                    type = typeParameter.type
                    kind = IrParameterKind.Regular
                },
                this
            )
            body = irBuiltIns.createIrBuilder(symbol).irBlockBody {
                +irReturn(irCall(constructor.symbol))
            }
        }
        val functionType = irBuiltIns.functionN(1).typeWith(typeParameter.type, kPojoClassSymbol.defaultType)
        val functionExpression = IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            functionType,
            lambda,
            IrStatementOrigin.LAMBDA
        )
        irSamConversion(functionExpression, kPojoFactorySymbol.defaultType)
    }

    /**
     * Build a factory that resolves serialized names to directly referenced enum entries. Generate
     * branches in declaration order and return null for an unknown name so the registry can
     * distinguish a miss.
     */
    @OptIn(UnsafeDuringIrConstructionAPI::class)
    private fun IrBuilderWithScope.buildEnumFactory(
        pluginContext: IrPluginContext,
        parent: IrFunction,
        enumClass: IrClass,
        entries: List<IrEnumEntry>
    ): IrExpression = with(pluginContext) {
        val factoryCreate = enumFactorySymbol.owner.functions.single { it.name == ProviderNames.create }
        val nameParameter = factoryCreate.parameters.single { it.kind == IrParameterKind.Regular }
        val lambda = irFactory.buildFun {
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = SpecialNames.ANONYMOUS
            visibility = DescriptorVisibilities.LOCAL
            returnType = factoryCreate.returnType
            modality = Modality.FINAL
        }.apply {
            this.parent = parent
            parameters = parameters + irFactory.buildValueParameter(
                IrValueParameterBuilder().apply {
                    name = ProviderNames.nameParameter
                    type = nameParameter.type
                    kind = IrParameterKind.Regular
                },
                this
            )
            body = irBuiltIns.createIrBuilder(symbol).irBlockBody {
                val nameParameter = parameters.single { it.kind == IrParameterKind.Regular }
                val branches = entries.map { entry ->
                    irBranch(
                        irEquals(irGet(nameParameter), irString(entry.name.asString())),
                        IrGetEnumValueImpl(
                            startOffset,
                            endOffset,
                            enumClass.defaultType,
                            entry.symbol
                        )
                    )
                } + irElseBranch(irNull(factoryCreate.returnType))
                +irReturn(irWhen(factoryCreate.returnType, branches))
            }
        }
        val functionType = irBuiltIns.functionN(1).typeWith(nameParameter.type, factoryCreate.returnType)
        val functionExpression = IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            functionType,
            lambda,
            IrStatementOrigin.LAMBDA
        )
        irSamConversion(functionExpression, enumFactorySymbol.defaultType)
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
