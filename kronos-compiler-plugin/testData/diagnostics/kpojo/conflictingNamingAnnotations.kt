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

import com.kotlinorm.annotations.Naming
import com.kotlinorm.annotations.NamingWith as CustomNaming
import com.kotlinorm.beans.config.NamingStrategy
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.interfaces.KronosNamingStrategy

object CustomNames : KronosNamingStrategy {
    override fun db2k(name: String): String = name
    override fun k2db(name: String): String = name
}

@Naming(NamingStrategy.LINE_HUMP)
<!KRONOS_CONFLICTING_NAMING_ANNOTATIONS!>@CustomNaming(CustomNames::class)<!>
class DuplicateNames(var userId: Int = 0) : KPojo

@CustomNaming(strategy = CustomNames::class)
<!KRONOS_CONFLICTING_NAMING_ANNOTATIONS!>@Naming(strategy = NamingStrategy.NONE)<!>
class ReverseOrder(var userId: Int = 0) : KPojo

// Different entities may each choose a strategy, including a subclass of a named base.
@Naming(NamingStrategy.NONE)
open class BaseRow(var userId: Int = 0) : KPojo

@CustomNaming(CustomNames::class)
class CustomRow : BaseRow()
