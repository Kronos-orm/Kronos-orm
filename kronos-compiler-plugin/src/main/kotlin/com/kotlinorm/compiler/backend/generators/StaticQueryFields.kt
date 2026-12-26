/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 */

package com.kotlinorm.compiler.backend.generators

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.declarations.buildField
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irExprBody
import org.jetbrains.kotlin.ir.builders.irGetField
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.createThisReceiverParameter
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.platform.jvm.isJvm

/**
 * Keep each file's syntax constants in a private JVM class with no references back
 * to the user's class or file initializer. For example, a top-level property calling
 * findUsers() during initialization must not see a partially initialized WHERE tree.
 * The JVM initializes this holder on first use and publishes its final fields once.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class StaticQueryFields(
    private val context: IrPluginContext,
    private val holderPrefix: String = "\$KronosSql\$"
) {
    private class FileHolders {
        val classes = mutableListOf<IrClass>()
        var used = 0
    }

    private val pending = mutableMapOf<IrFile, FileHolders>()
    private var reservedNames: MutableSet<FqName>? = null
    private val multiFile = FqName("kotlin.jvm.JvmMultifileClass")
    private val customFacade = FqName("kotlin.jvm.JvmName")

    /**
     * Publish a private field only after the entire initializer can be emitted.
     * The reader lives on the same class so private field access is legal on JVM 8
     * even when the call comes from a nested class or a generated lambda.
     */
    fun read(
        file: IrFile,
        call: IrCall,
        weight: Int,
        initializer: (IrBuilderWithScope) -> IrExpression?
    ): IrCall? {
        if (!supportsHolder(file, weight)) return null
        val owners = pending.getOrPut(file) { FileHolders() }
        val current = owners.classes.lastOrNull()
        // A range costs two leaves. A larger tree gets a fresh holder rather
        // than exhausting the bytecode budget for subsequent sites in this file.
        val holder = if (current == null || owners.used + weight > MAX_INITIALIZER_UNITS) {
            newHolder(file, owners.classes.size) ?: return null
        } else current
        val index = holder.declarations.size / 2
        val field = context.irFactory.buildField {
            name = Name.identifier("site$index")
            type = context.irBuiltIns.anyType
            visibility = DescriptorVisibilities.PRIVATE
            isStatic = true
            isFinal = true
        }.apply { parent = holder }
        val builder = DeclarationIrBuilder(context, field.symbol, call.startOffset, call.endOffset)
        val value = initializer(builder) ?: return null
        field.type = value.type
        field.initializer = builder.irExprBody(value)

        val reader = holder.staticReader(field, index)
        holder.declarations.add(field)
        holder.declarations.add(reader)
        if (holder !== current) {
            owners.classes.add(holder)
            owners.used = 0
            reservedNames?.add(file.packageFqName.child(holder.name))
        }
        owners.used += weight
        return builder.irCall(reader.symbol)
    }

    /** Only JVM source files with their own facade can own a bounded initializer. */
    private fun supportsHolder(file: IrFile, weight: Int): Boolean =
        context.platform?.isJvm() == true && file.fileEntry.name.endsWith(".kt") &&
            !file.hasAnnotation(multiFile) && weight in 1..MAX_INITIALIZER_UNITS

    /**
     * A private field has no generated Kotlin property. Emit the read in its owner
     * so the VM needs neither nestmate access nor a class instance. The resulting
     * method is a single GETSTATIC followed by ARETURN.
     */
    private fun IrClass.staticReader(field: IrField, index: Int): IrSimpleFunction {
        val reader = context.irFactory.buildFun {
            name = Name.identifier("read$index")
            origin = IrDeclarationOrigin.DEFINED
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
            returnType = field.type
        }.apply { parent = this@staticReader }
        reader.body = DeclarationIrBuilder(context, reader.symbol).irBlockBody {
            +irReturn(irGetField(null, field))
        }
        return reader
    }

    /**
     * Anchor names to a real class when available, including class-only files that
     * can legally share a file name. Top-level-only files already have a unique
     * JVM file facade. Reject collisions rather than changing a user's declarations.
     */
    private fun newHolder(file: IrFile, part: Int): IrClass? {
        val anchor = holderAnchor(file) ?: return null
        val suffix = if (part == 0) "" else "\$Part$part"
        val holderName = Name.identifier(holderPrefix + anchor + suffix)
        val names = reservedNames ?: existingHolderNames(file).also { reservedNames = it }
        if (file.packageFqName.child(holderName) in names) return null
        return context.irFactory.buildClass {
            origin = IrDeclarationOrigin.DEFINED
            visibility = DescriptorVisibilities.PRIVATE
            kind = ClassKind.CLASS
            modality = Modality.FINAL
            name = holderName
        }.apply {
            parent = file
            superTypes = listOf(context.irBuiltIns.anyType)
            createThisReceiverParameter()
        }
    }

    /** A custom facade can let two source files of the same name share a package. */
    private fun holderAnchor(file: IrFile): String? {
        val firstClass = file.declarations.firstOrNull { it is IrClass } as? IrClass
        if (firstClass != null) return firstClass.name.asString()
        if (file.hasAnnotation(customFacade)) return null
        val stem = file.fileEntry.name.substringAfterLast('/').substringAfterLast('\\').removeSuffix(".kt")
        if (stem.isEmpty() || !stem.all { it.isLetterOrDigit() || it == '_' }) return null
        return "File\$$stem"
    }

    /** A source can backtick-escape a generated-looking class name. Scan the module once. */
    private fun existingHolderNames(file: IrFile): MutableSet<FqName> = mutableSetOf<FqName>().apply {
        for (source in file.module.files) {
            for (declaration in source.declarations) {
                if (declaration is IrClass && declaration.name.asString().startsWith(holderPrefix)) {
                    add(source.packageFqName.child(declaration.name))
                }
            }
        }
    }

    /** Finish traversal before adding declarations to the file's live iterator. */
    fun finish(file: IrFile) {
        pending.remove(file)?.let { file.declarations.addAll(it.classes) }
    }

    companion object {
        // Reserve up to 256 bytecode bytes per leaf (including its connective,
        // construction of frozen identifiers and PUTSTATIC). This leaves a quarter
        // of the JVM's 64 KiB method limit for lowering and wider instructions.
        const val MAX_INITIALIZER_UNITS = 192
    }
}
