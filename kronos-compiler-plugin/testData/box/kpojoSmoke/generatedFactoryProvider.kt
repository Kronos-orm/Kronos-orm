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

@file:OptIn(com.kotlinorm.annotations.InternalKronosApi::class)

// Verifies that the generated KPojo factory provider resolves KType values to direct constructors.

import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.utils.EnumFactory
import com.kotlinorm.utils.GeneratedTypeProvider
import com.kotlinorm.utils.GeneratedTypeRegistrar
import com.kotlinorm.utils.KPojoFactory
import java.security.MessageDigest
import kotlin.reflect.KType
import kotlin.reflect.typeOf

data class FactoryProviderUser(
    var id: Int? = null,
    var name: String? = null,
) : KPojo

data class FactoryProviderRequiredUser(
    var id: Int,
) : KPojo

// One more type than a JVM registration batch. Each needs its own actual class symbol.
class BatchRow01 : KPojo
class BatchRow02 : KPojo
class BatchRow03 : KPojo
class BatchRow04 : KPojo
class BatchRow05 : KPojo
class BatchRow06 : KPojo
class BatchRow07 : KPojo
class BatchRow08 : KPojo
class BatchRow09 : KPojo
class BatchRow10 : KPojo
class BatchRow11 : KPojo
class BatchRow12 : KPojo
class BatchRow13 : KPojo
class BatchRow14 : KPojo
class BatchRow15 : KPojo
class BatchRow16 : KPojo
class BatchRow17 : KPojo

/** Crossing a helper boundary must preserve factory identity, order and exactly-once delivery. */
private fun verifyBatchedFactories(contributions: List<KPojoContribution>) {
    val rows = contributions.filter { it.ownerId.startsWith("BatchRow") }
    val expected = (1..17).map { "BatchRow" + it.toString().padStart(2, '0') }
    check(rows.map { it.ownerId } == expected) { rows.map { it.ownerId } }
    for (row in rows) {
        check(row.factory.create(row.type)::class.simpleName == row.ownerId)
    }
}

class FactoryContainer {
    class SecondaryOnly private constructor(val name: String, val id: Int) : KPojo {
        internal constructor(id: Int = 42) : this("secondary", id)
    }
}

/**
 * A private primary constructor cannot be called by the provider. The internal
 * secondary constructor can be called without arguments and must apply its own default.
 */
private fun verifySecondaryFactory(contributions: List<KPojoContribution>) {
    val type = typeOf<FactoryContainer.SecondaryOnly>()
    val contribution = contributions.single { it.type == type }
    val row = contribution.factory.create(type)
    check(row is FactoryContainer.SecondaryOnly)
    check(row.id == 42)
    check(row.name == "secondary")
}

/**
 * A local class is eligible when its constructor is self-contained. Even if
 * every declared parameter is optional, reading a value from this function
 * makes construction outside the lexical scope impossible.
 */
private fun verifyLocalFactories(contributions: List<KPojoContribution>, seed: Int) {
    class Independent(val id: Int = 7) : KPojo
    class Capturing : KPojo {
        val id = seed
    }

    // Keep the captured value live and prove that no detached factory was published for it.
    check(Capturing().id == seed)
    check(contributions.none { it.type == typeOf<Capturing>() })
    val type = typeOf<Independent>()
    val entry = contributions.single { it.type == type }
    val row = entry.factory.create(type)
    check(row is Independent)
    check(row.id == 7)
}

/**
 * Read the generated provider through the registrar contract. Keep the factory
 * itself so each test can create fresh instances and inspect constructor defaults.
 */
private fun GeneratedTypeProvider.collectFactories(): List<KPojoContribution> {
    val contributions = mutableListOf<KPojoContribution>()
    // Registration must only describe the factories, never instantiate the models.
    contributeTo(object : GeneratedTypeRegistrar {
        override fun registerKPojo(
            type: KType,
            ownerId: String,
            constructorSignature: String,
            factory: KPojoFactory
        ) {
            contributions += KPojoContribution(type, ownerId, constructorSignature, factory)
        }

        override fun registerEnum(type: KType, entryNames: List<String>, factory: EnumFactory) = Unit
    })

    return contributions
}

/** Check public no-argument invocation and ensure required constructor arguments exclude a factory. */
fun box(): String {
    val identity = generatedProviderIdentity("kronos-test:main")
    val providerClass = Class.forName(identity.second)
    val provider = providerClass.getDeclaredConstructor().newInstance() as GeneratedTypeProvider
    check(provider.id == identity.first)
    val contributions = provider.collectFactories()
    check(contributions.none { it.type == typeOf<FactoryProviderRequiredUser>() })
    verifyBatchedFactories(contributions)
    verifySecondaryFactory(contributions)
    verifyLocalFactories(contributions, seed = 19)
    return verifyPrimaryFactory(contributions)
}

/**
 * A successful factory must preserve the owner and constructor identity.
 * Calling it twice must apply the nullable defaults to distinct instances.
 */
private fun verifyPrimaryFactory(contributions: List<KPojoContribution>): String {
    val contribution = contributions.singleOrNull { it.type == typeOf<FactoryProviderUser>() }
        ?: return "Fail: factory did not contribute ${typeOf<FactoryProviderUser>()}"
    val first = contribution.factory.create(typeOf<FactoryProviderUser>()) as? FactoryProviderUser
    val second = contribution.factory.create(typeOf<FactoryProviderUser>()) as? FactoryProviderUser
    // Verify constructor metadata separately from the values created by the factory.
    check(contribution.ownerId == "FactoryProviderUser")
    check(contribution.constructorSignature.startsWith("FactoryProviderUser("))
    checkNotNull(first)
    checkNotNull(second)
    check(first.id == null)
    check(first.name == null)
    check(first !== second)
    return "OK"
}

fun generatedProviderIdentity(moduleCoordinate: String): Pair<String, String> {
    val hash = MessageDigest.getInstance("SHA-256")
        .digest(moduleCoordinate.toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
        .take(16)
    return "$moduleCoordinate#$hash" to
        "com.kotlinorm.generated.factory.KronosGeneratedTypeProvider_$hash"
}

data class KPojoContribution(
    val type: KType,
    val ownerId: String,
    val constructorSignature: String,
    val factory: KPojoFactory,
)
