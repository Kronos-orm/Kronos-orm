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

package com.kotlinorm.utils

import com.kotlinorm.Kronos
import com.kotlinorm.annotations.InternalKronosApi
import com.kotlinorm.exceptions.InvalidKPojoFactoryResult
import com.kotlinorm.exceptions.KPojoConstructionException
import com.kotlinorm.exceptions.MissingKPojoFactory
import com.kotlinorm.interfaces.KPojo
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.typeOf

/**
 * Creates a fresh, empty instance for one complete logical KPojo [KType].
 *
 * A factory only constructs the object; field assignment and value conversion
 * remain in the normal mapper/ValueCodec flow. Implementations must return a
 * type-compatible fresh instance and may not use reflection as a fallback.
 */
fun interface KPojoFactory {
    /**
     * Creates one fresh instance for the exact complete [type].
     *
     * @param type exact requested KPojo type; generic KPojo types are rejected
     * @return fresh KPojo matching [type], ignoring only top-level nullability
     */
    fun create(type: KType): KPojo
}

/**
 * Registration handle for one exact KPojo factory override.
 *
 * Closing is idempotent and removes only this registration. The next older
 * user registration or generated factory becomes visible after close.
 */
interface KPojoFactoryRegistration : AutoCloseable {
    /**
     * Removes this override from future exact-type lookups.
     * Repeated calls have no effect.
     */
    override fun close()
}

/** Each registration has its own identity, even when a caller registers the same factory twice. */
private class UserFactoryEntry(val factory: KPojoFactory)

private object KPojoFactories {
    private val lock = StaticTypeMetadataLock()

    // Only registration and close copy the affected stack. Readers never observe a partially updated map.
    @Volatile
    private var userFactories: Map<KTypeKey, List<UserFactoryEntry>> = emptyMap()

    /** Publish a new stack under the writer lock. Closing an older handle leaves newer overrides intact. */
    fun register(type: KType, factory: KPojoFactory): KPojoFactoryRegistration {
        val key = factoryTypeKey(type)
        val entry = UserFactoryEntry(factory)
        lock.withLock {
            userFactories = userFactories + (key to (userFactories[key].orEmpty() + entry))
        }
        return object : KPojoFactoryRegistration {
            private var closed = false

            override fun close() {
                lock.withLock {
                    if (closed) return@withLock
                    // Read the current stack here since other handles may have changed it since registration.
                    val remaining = userFactories[key].orEmpty() - entry
                    userFactories = if (remaining.isEmpty()) userFactories - key else userFactories + (key to remaining)
                    closed = true
                }
            }
        }
    }

    fun hasUserFactory(type: KType): Boolean {
        if (userFactories.isEmpty() && type.isRuntimeType()) return false
        val key = KTypeKey.from(type, ignoreTopLevelNullability = true)
        return key in userFactories
    }

    fun create(type: KType): KPojo = create(type, null) { generatedTypeMetadata().kPojoFactory(type)?.factory }

    /** Select the latest override before resolving a generated constructor. Neither callback runs under a lock. */
    inline fun create(type: KType, validatedKey: KTypeKey?, generated: () -> KPojoFactory?): KPojo {
        val key = validatedKey ?: factoryTypeKey(type)
        val snapshot = userFactories
        val custom = if (snapshot.isEmpty()) null else snapshot[key]?.lastOrNull()?.factory
        val factory = custom ?: generated() ?: throw MissingKPojoFactory(type)
        // A custom type can change during the callback, so only reuse keys for stable declarations.
        val reusableKey = validatedKey ?: key.takeIf { type.isRuntimeType() }
        return invokeFactory(type, factory).validateFactoryResult(type, reusableKey)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun invokeFactory(type: KType, factory: KPojoFactory): KPojo = try {
        factory.create(type)
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Error) {
        throw cause
    } catch (cause: Throwable) {
        throw KPojoConstructionException(type, cause)
    }
}

private fun factoryTypeKey(type: KType): KTypeKey {
    if (type.classifier !is KClass<*>) {
        throw com.kotlinorm.exceptions.UnsupportedType(type, "classifier must be a concrete class")
    }
    platformValidateKPojoFactoryType(type)
    if (type.arguments.isNotEmpty()) {
        throw com.kotlinorm.exceptions.UnsupportedType(type, "generic KPojo types are not supported yet")
    }
    return KTypeKey.from(type, ignoreTopLevelNullability = true)
}

/**
 * Validate every object, including those returned by the same factory on successive rows.
 * A validated plan always describes a concrete non-generic type. Only canonical runtime
 * types may omit building a recursive key, since custom KType accessors can change.
 */
private fun KPojo.validateFactoryResult(requestedType: KType, validatedKey: KTypeKey?): KPojo {
    val actualType = __kType
    // Generated entities often return the validated typeOf object itself. Still read __kType on each row.
    if (validatedKey != null && actualType === requestedType) return this
    val requestedKey = validatedKey ?: KTypeKey.from(requestedType, ignoreTopLevelNullability = true)
    val matches = if (validatedKey != null && actualType.isRuntimeType()) {
        actualType.classifier == requestedKey.classifier && actualType.arguments.isEmpty()
    } else {
        // Include generic arguments even when a synthetic type reports the expected classifier.
        KTypeKey.from(actualType, ignoreTopLevelNullability = true) == requestedKey
    }
    if (!matches) {
        throw InvalidKPojoFactoryResult(
            requestedType,
            actualType,
            "expected complete KType $requestedType, ignoring only top-level nullability, got $actualType"
        )
    }
    return this
}

/**
 * Construction state for one exact type, used by a result traversal or a generated query context.
 * Initialization never resolves a type or loads providers. Only the verified key and frozen generated
 * factory are reused. Every create call selects the latest user override, invokes the chosen factory and
 * checks its result. The result mapper retains its duplicate-instance check.
 */
@InternalKronosApi
class KPojoConstructionPlan(private val type: KType) {
    // These are the only immutable facts we retain across rows. Direct fields avoid
    // two Lazy delegates per traversal. Concurrent first reads may resolve the same
    // key and frozen factory, but only publish successfully initialized values.
    @Volatile private var validatedKey: KTypeKey? = null
    @Volatile private var generated: KPojoFactory? = null

    /**
     * Forwarding KTypes can change classifier, so never retain their lookup key.
     * A user override can appear even after a generated factory has been selected.
     * Resolve the generated fallback only when the live registry has no override.
     */
    fun create(): KPojo {
        val key = validatedKey ?: resolveKey() ?: return KPojoFactories.create(type)
        return KPojoFactories.create(type, key) {
            generated ?: generatedTypeMetadata().kPojoFactory(key)?.factory?.also { generated = it }
        }
    }

    /** Defer classification and validation until the cursor actually produces a row. */
    private fun resolveKey(): KTypeKey? {
        if (!type.isRuntimeType()) return null
        return factoryTypeKey(type).also { validatedKey = it }
    }
}

/**
 * Registers one exact KPojo factory override in the process-wide registry.
 *
 * @param type complete, concrete and currently non-generic KPojo type
 * @param factory fresh-instance constructor for [type]
 * @return idempotent registration handle scoped to this override
 */
internal fun registerKPojoFactory(type: KType, factory: KPojoFactory): KPojoFactoryRegistration =
    KPojoFactories.register(type, factory)

/**
 * Creates a fresh KPojo through the highest-priority exact factory.
 *
 * @param type complete, concrete and currently non-generic KPojo type
 * @return type-validated fresh instance
 */
internal fun createKPojo(type: KType): KPojo = KPojoFactories.create(type)

/** Checks an explicit user override without freezing generated metadata. */
internal fun hasRegisteredKPojoFactory(type: KType): Boolean = KPojoFactories.hasUserFactory(type)

/**
 * Registers a factory override for exact [T]. Later registrations win, and
 * closing the returned handle restores the previous user or generated factory.
 *
 * @param factory fresh-instance constructor for [T]
 * @return idempotent exact-type registration handle
 * @throws com.kotlinorm.exceptions.UnsupportedType when [T] is unsupported
 */
inline fun <reified T : KPojo> registerKPojo(noinline factory: () -> T): KPojoFactoryRegistration =
    Kronos.registerKPojoFactory(typeOf<T>(), KPojoFactory { factory() })

/**
 * Creates a fresh [T] through the exact generated or highest-priority user
 * factory registered for its complete reified KType.
 *
 * @return fresh type-validated [T]
 * @throws com.kotlinorm.exceptions.KPojoFactoryException when construction fails
 */
inline fun <reified T : KPojo> createKPojo(): T = Kronos.createKPojo(typeOf<T>()) as T
