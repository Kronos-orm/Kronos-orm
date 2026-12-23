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

import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.join.join

@Table("invoice")
data class Invoice(var id: Int = 0) : KPojo

@Table("payment")
data class Payment(var invoice: Int = 0, var amount: Int = 0) : KPojo

data class InvoiceTotal(val id: Int, val amount: Int)

fun invalidOuterJoinArgument() {
    Invoice().join(Payment()) { invoice, payment ->
        leftJoin { invoice.id == payment.invoice }
            .select { InvoiceTotal(invoice.id, <!KRONOS_OUTER_JOIN_REQUIRES_NULLABLE_ARGUMENT!>payment.amount<!>) }
    }
}
