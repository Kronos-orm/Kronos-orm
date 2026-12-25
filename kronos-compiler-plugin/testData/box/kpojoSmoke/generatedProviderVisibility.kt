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

// Verifies generated providers retain accessible KPojo and enum metadata while omitting non-constructible shapes.

import com.kotlinorm.annotations.Ignore
import com.kotlinorm.annotations.Serialize
import com.kotlinorm.beans.dsl.KSelectable
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.select.select
import com.kotlinorm.utils.EnumFactory
import com.kotlinorm.utils.GeneratedTypeProvider
import com.kotlinorm.utils.GeneratedTypeRegistrar
import com.kotlinorm.utils.KPojoFactory
import java.security.MessageDigest
import kotlin.reflect.KType
import kotlin.reflect.typeOf

enum class PublicVisibilityStatus { READY, DONE }

internal enum class InternalVisibilityStatus { INTERNAL }

data class PublicVisibilityEntity(
    var status: PublicVisibilityStatus = PublicVisibilityStatus.READY,
) : KPojo

internal data class InternalVisibilityEntity(
    var status: InternalVisibilityStatus = InternalVisibilityStatus.INTERNAL,
) : KPojo

class PublicDefaultArgumentsKPojo(
    var id: Int = 7,
) : KPojo

class PublicInternalConstructorKPojo internal constructor() : KPojo

private enum class PrivateSerializedStatus { HIDDEN }
private enum class PrivateIgnoredStatus { HIDDEN }

internal class SerializedPrivateEnumEntity : KPojo {
    @Ignore
    private var ignored: PrivateIgnoredStatus? = null

    @Serialize
    private var status: PrivateSerializedStatus? = null

    @Serialize
    private var statuses: List<PrivateSerializedStatus> = emptyList()
}

class EnumProjectionSource : KPojo {
    var current: PublicVisibilityStatus? = null
    @Serialize
    var previous: PublicVisibilityStatus? = null
}

private inline fun <reified T : KPojo> KSelectable<T>.selectedResultType(): KType = typeOf<T>()

/**
 * The source class has resolved FIR annotations. Its generated projection has only IR
 * property annotations. Both factories must preserve the same per-column serialization
 * policy even when a projected alias differs from the original name.
 */
private fun checkEnumProjection(factories: Map<KType, KPojoFactory>) {
    val source = typeOf<EnumProjectionSource>()
    val projection = EnumProjectionSource().select { [it.current, it.previous.alias("archived")] }.selectedResultType()
    check(source != projection)
    for ((type, serialized) in listOf(source to "previous", projection to "archived")) {
        val fields = factories.getValue(type).create(type).__columns.associateBy { it.name }
        check(!fields.getValue("current").serializable)
        check(fields.getValue(serialized).serializable)
    }
}

abstract class PublicAbstractKPojo : KPojo

sealed class PublicSealedKPojo : KPojo

object PublicObjectKPojo : KPojo

interface PublicKPojoContract : KPojo

class PublicRequiredConstructorKPojo(val id: Int) : KPojo

class PublicPartiallyDefaultedKPojo(val id: Int, val name: String = "") : KPojo

class PublicPrivateConstructorKPojo private constructor() : KPojo

open class PublicProtectedConstructorKPojo protected constructor() : KPojo

class PublicVisibilityOwner {
    inner class InnerKPojo : KPojo
}

/**
 * Capture actual registrations from the generated provider and inspect both factory kinds.
 * Constructing the projected type tests its provider entry without executing a database query.
 */
fun box(): String {
    val kPojoFactories = linkedMapOf<KType, KPojoFactory>()
    val enumFactories = linkedMapOf<KType, EnumFactory>()
    generatedProvider().contributeTo(object : GeneratedTypeRegistrar {
        override fun registerKPojo(
            type: KType,
            ownerId: String,
            constructorSignature: String,
            factory: KPojoFactory,
        ) {
            kPojoFactories[type] = factory
        }

        override fun registerEnum(type: KType, entryNames: List<String>, factory: EnumFactory) {
            enumFactories[type] = factory
        }
    })

    // Each successful construction must yield the requested type and use constructor defaults.
    kPojoFactories.create<PublicVisibilityEntity>()
    kPojoFactories.create<InternalVisibilityEntity>()
    check(kPojoFactories.create<PublicDefaultArgumentsKPojo>().id == 7)
    kPojoFactories.create<PublicInternalConstructorKPojo>()
    kPojoFactories.create<SerializedPrivateEnumEntity>()
    checkEnumProjection(kPojoFactories)
    checkExcludedFactories(kPojoFactories)
    return verifyEnumFactories(enumFactories)
}

private inline fun <reified T : KPojo> Map<KType, KPojoFactory>.create(): T {
    val key = typeOf<T>()
    val instance = getValue(key).create(key)
    check(instance is T) { "Factory for $key returned $instance" }
    return instance
}

/** Abstract, inaccessible and argument-requiring declarations cannot supply a fresh instance. */
private fun checkExcludedFactories(kPojoFactories: Map<KType, KPojoFactory>) {
    val nonConstructibleTypes = setOf(
        typeOf<PublicAbstractKPojo>(),
        typeOf<PublicSealedKPojo>(),
        typeOf<PublicObjectKPojo>(),
        typeOf<PublicKPojoContract>(),
        typeOf<PublicRequiredConstructorKPojo>(),
        typeOf<PublicPartiallyDefaultedKPojo>(),
        typeOf<PublicPrivateConstructorKPojo>(),
        typeOf<PublicProtectedConstructorKPojo>(),
        typeOf<PublicVisibilityOwner.InnerKPojo>(),
    )
    val contributedNonConstructibleTypes = kPojoFactories.keys.intersect(nonConstructibleTypes)
    check(contributedNonConstructibleTypes.isEmpty()) {
        "Fail: non-constructible KPojo factories were $contributedNonConstructibleTypes"
    }
}

/**
 * Accessible declarations own their readers. Hidden enum fields excluded by mapping rules
 * must neither force a reader nor prevent the enclosing model factory from being emitted.
 */
private fun verifyEnumFactories(enumFactories: Map<KType, EnumFactory>): String {
    val publicEnumFactory = enumFactories[typeOf<PublicVisibilityStatus>()]
        ?: return "Fail: public enum factory was not contributed"
    if (publicEnumFactory.create("DONE") != PublicVisibilityStatus.DONE) {
        return "Fail: public enum factory did not decode DONE"
    }
    val internalEnumFactory = enumFactories[typeOf<InternalVisibilityStatus>()]
        ?: return "Fail: internal enum factory was not contributed"
    if (internalEnumFactory.create("INTERNAL") != InternalVisibilityStatus.INTERNAL) {
        return "Fail: internal enum factory did not decode INTERNAL"
    }
    if (typeOf<PrivateIgnoredStatus>() in enumFactories) {
        return "Fail: fully ignored private enum factory was contributed"
    }
    if (typeOf<PrivateSerializedStatus>() in enumFactories) {
        return "Fail: optional serialized private enum factory was contributed"
    }
    return "OK"
}

/** Load the same module provider that the test compiler configured for the main module. */
private fun generatedProvider(): GeneratedTypeProvider {
    val moduleCoordinate = "kronos-test:main"
    val hash = MessageDigest.getInstance("SHA-256")
        .digest(moduleCoordinate.toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
        .take(16)
    val fqName = "com.kotlinorm.generated.factory.KronosGeneratedTypeProvider_$hash"
    return Class.forName(fqName).getDeclaredConstructor().newInstance() as GeneratedTypeProvider
}
