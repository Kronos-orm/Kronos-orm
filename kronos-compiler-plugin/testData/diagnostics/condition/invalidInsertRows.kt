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

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select

data class Input(var id: Int = 0) : KPojo

fun invalidInsertRows() {
    Input().select().insertInto<Input> { <!KRONOS_INVALID_INSERT_ROWS!>[[it.id], [it.id, it.id]]<!> }
    Input().select().insertInto<Input> { <!KRONOS_INVALID_INSERT_ROWS!>[it.id, [it.id]]<!> }
    Input().select().insertInto<Input> { <!KRONOS_INVALID_INSERT_ROWS!>[[[it.id]]]<!> }
    Input().select().insertInto<Input> { <!KRONOS_INSERT_SELECT_VALUE_COUNT_MISMATCH!>[[it.id, 1], [it.id, 2]]<!> }
    Input().select().insertInto<Input> { [[it.id], [<!KRONOS_INSERT_SELECT_VALUE_TYPE_MISMATCH!>"wrong"<!>]] }
}
