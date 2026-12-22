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

import com.kotlinorm.annotations.Column
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.NamingStrategy

object CustomNames : NamingStrategy {
    override fun db2k(name: String): String = name
    override fun k2db(name: String): String = name
}

@Table(
    naming = Naming.LINE_HUMP,
    namingWith = <!KRONOS_CONFLICTING_NAMING_STRATEGIES!>CustomNames::class<!>
)
class DuplicateTableNames(var userId: Int = 0) : KPojo

@Table
class DuplicateColumnNames(
    @Column(
        namingWith = <!KRONOS_CONFLICTING_NAMING_STRATEGIES!>CustomNames::class<!>,
        naming = Naming.NONE
    )
    var userId: Int = 0
) : KPojo

// Positional arguments use the same parameter mapping, even with an explicit table name.
@Table("users", Naming.NONE, <!KRONOS_CONFLICTING_NAMING_STRATEGIES!>CustomNames::class<!>)
class PositionalNames(var userId: Int = 0) : KPojo

// A table and a column are separate scopes. Neither explicit sentinel selects a strategy.
@Table(naming = Naming.NONE, namingWith = NamingStrategy::class)
class IndependentNames(
    @Column(naming = Naming.INHERIT, namingWith = CustomNames::class)
    var userId: Int = 0,
    @Column(naming = Naming.INHERIT, namingWith = NamingStrategy::class)
    var loginCount: Int = 0,
    @Column
    var displayName: String = ""
) : KPojo

@Table(namingWith = CustomNames::class, naming = Naming.INHERIT)
class CustomTable(
    @Column(naming = Naming.LINE_HUMP) var userId: Int = 0
) : KPojo
