/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package syntaxcompatibility

import com.kotlinorm.syntax.limit.SqlLimit

// The test extension supplies a shared initializer only after checking the full syntax ABI.
private fun page(): SqlLimit = error("Missing generated limit")

fun box(): String {
    val result = page()
    check(result == SqlLimit.limit(7, 0))
    check(result === page())
    return "OK"
}
