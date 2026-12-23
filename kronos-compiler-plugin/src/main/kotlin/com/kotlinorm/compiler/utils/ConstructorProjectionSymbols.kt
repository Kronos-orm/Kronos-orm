/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

package com.kotlinorm.compiler.utils

import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/** Core signatures used only after overload resolution has selected a DTO constructor. */
internal val ConstructorSelectClauseClassId =
    ClassId.topLevel(SelectPackageFqName.child(Name.identifier("ConstructorSelectClause")))
internal val JoinedConstructorSelectClauseClassId =
    ClassId.topLevel(JoinPackageFqName.child(Name.identifier("JoinedConstructorSelectClause")))
private val constructorProjectionName = Name.identifier("selectConstructorProjection")
internal val SelectConstructorProjectionCallableId = CallableId(SelectPackageFqName, constructorProjectionName)
internal val JoinSelectConstructorProjectionCallableId = CallableId(JoinPackageFqName, constructorProjectionName)

/** Each argument owns a physical column, even when the same expression occurs twice. */
internal fun constructorArgumentLabel(position: Int) = "__kronos_arg_$position"
