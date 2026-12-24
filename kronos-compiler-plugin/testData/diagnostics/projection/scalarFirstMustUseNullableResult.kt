/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

// Verifies the compiler rejects first() when it would become a nullable scalar subquery.

import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select

@Table("tb_scalar_first_diagnostic_user")
data class ScalarFirstDiagnosticUser(var id: Int? = null) : KPojo

@Table("tb_scalar_first_diagnostic_order")
data class ScalarFirstDiagnosticOrder(var userId: Int? = null, var amount: Int? = null) : KPojo

fun invalidScalarFirst() {
    ScalarFirstDiagnosticUser().select { user ->
        [
            user.id,
            <!KRONOS_SCALAR_FIRST_REQUIRES_NULLABLE_RESULT!>ScalarFirstDiagnosticOrder()
                .select { it.amount }
                .where { it.userId == user.id }
                .first()<!> to "amount"
        ]
    }
}
