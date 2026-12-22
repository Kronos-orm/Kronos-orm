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

import com.kotlinorm.annotations.NamingWith
import com.kotlinorm.beans.config.NamingStrategy
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosNamingStrategy

class InstanceNames : KronosNamingStrategy {
    override fun db2k(name: String): String = name
    override fun k2db(name: String): String = name
}

@NamingWith(<!KRONOS_NAMING_STRATEGY_MUST_BE_OBJECT!>InstanceNames::class<!>)
class ClassStrategy(var userId: Int = 0) : KPojo

@NamingWith(strategy = <!KRONOS_NAMING_STRATEGY_MUST_BE_OBJECT!>KronosNamingStrategy::class<!>)
class InterfaceStrategy(var userId: Int = 0) : KPojo

@NamingWith(<!KRONOS_NAMING_STRATEGY_MUST_BE_OBJECT!>NamingStrategy::class<!>)
class EnumStrategy(var userId: Int = 0) : KPojo

typealias AliasNames = InstanceNames

@NamingWith(strategy = <!KRONOS_NAMING_STRATEGY_MUST_BE_OBJECT!>AliasNames::class<!>)
class AliasStrategy(var userId: Int = 0) : KPojo

object Strategies {
    object Nested : KronosNamingStrategy {
        override fun db2k(name: String): String = name
        override fun k2db(name: String): String = name
    }
}

@NamingWith(strategy = Strategies.Nested::class)
class NestedStrategy(var userId: Int = 0) : KPojo
