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
import com.kotlinorm.beans.config.NamingStrategy
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosNamingStrategy

class InstanceNames : KronosNamingStrategy {
    override fun db2k(name: String): String = name
    override fun k2db(name: String): String = name
}

typealias AliasNames = InstanceNames
interface DerivedNames : KronosNamingStrategy

@Table(namingWith = <!KRONOS_NAMING_STRATEGY_MUST_BE_OBJECT!>InstanceNames::class<!>)
class ClassStrategy(var userId: Int = 0) : KPojo

class InvalidColumns(
    @Column(namingWith = <!KRONOS_NAMING_STRATEGY_MUST_BE_OBJECT!>DerivedNames::class<!>)
    var userId: Int = 0,
    @Column(namingWith = <!KRONOS_NAMING_STRATEGY_MUST_BE_OBJECT!>NamingStrategy::class<!>)
    var loginCount: Int = 0
) : KPojo {
    @Column(namingWith = <!KRONOS_NAMING_STRATEGY_MUST_BE_OBJECT!>AliasNames::class<!>)
    var displayName: String = ""
}

object Strategies {
    object Nested : KronosNamingStrategy {
        override fun db2k(name: String): String = name
        override fun k2db(name: String): String = name
    }
    object Unrelated
}

// Only the Kotlin KClass bound should reject objects that do not implement the contract.
@Table(namingWith = <!ARGUMENT_TYPE_MISMATCH!>Strategies.Unrelated::class<!>)
class WrongContract(
    @Column(namingWith = <!ARGUMENT_TYPE_MISMATCH!>Strategies.Unrelated::class<!>)
    var userId: Int = 0
) : KPojo

@Table(namingWith = Strategies.Nested::class)
class NestedStrategy(
    @Column(namingWith = Strategies.Nested::class) var userId: Int = 0
) : KPojo
