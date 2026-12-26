package com.kotlinorm.integration.suites

import com.kotlinorm.Kronos
import com.kotlinorm.integration.fixtures.COMPLEX_CANCELLED_STATUS
import com.kotlinorm.integration.fixtures.COMPLEX_OPEN_STATUS
import com.kotlinorm.integration.fixtures.COMPLEX_PAID_STATUS
import com.kotlinorm.integration.fixtures.ComplexCustomer
import com.kotlinorm.integration.fixtures.ComplexCustomerCard
import com.kotlinorm.integration.fixtures.ComplexCustomerRow
import com.kotlinorm.integration.fixtures.ComplexCustomerSearchRow
import com.kotlinorm.integration.fixtures.ComplexInvoice
import com.kotlinorm.integration.fixtures.ComplexJoinSubqueryRow
import com.kotlinorm.integration.fixtures.OuterPayment
import com.kotlinorm.integration.profiles.IntegrationScenarioProfile
import com.kotlinorm.integration.support.IntegrationDatabaseEnvironment
import com.kotlinorm.integration.support.IntegrationSuiteSupport
import com.kotlinorm.interfaces.KAtomicQueryTask
import com.kotlinorm.interfaces.KronosConnector
import com.kotlinorm.interfaces.KronosRow
import com.kotlinorm.interfaces.KronosRowFirstResult
import com.kotlinorm.interfaces.KronosRowMappingDataSourceWrapper
import com.kotlinorm.orm.ddl.schema
import com.kotlinorm.orm.delete.delete
import com.kotlinorm.orm.insert.insert
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.pagination.Cursor
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.orm.select.find
import com.kotlinorm.orm.union.unionAll
import com.kotlinorm.orm.update.update
import java.util.concurrent.CompletableFuture
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

abstract class ComplexQueryProjectionIntegrationSuite(
    environment: IntegrationDatabaseEnvironment,
    profile: IntegrationScenarioProfile,
) : IntegrationSuiteSupport(environment, profile) {
    private fun globalCustomer() = ComplexCustomer().select().where { it.id == 1 }.first()

    context(_: KronosConnector)
    private fun tenantCustomer() = ComplexCustomer().select().where { it.id == 1 }.first()

    /**
     * A context is resolved at each call site. A regular helper cannot inherit its
     * caller's wrapper, while a context helper must work even if global lookup fails.
     */
    @Test
    fun contextIsLexicalAndExplicitWrappersTakePrecedence() {
        recreateComplexTables()
        val previous = Kronos.dataSource
        try {
            var calls = 0
            Kronos.dataSource = { calls++; wrapper }
            with(wrapper) {
                assertEquals("Ada", globalCustomer().name)
                val afterGlobal = calls
                check(afterGlobal > 0)
                assertEquals("Ada", tenantCustomer().name)
                assertEquals(afterGlobal, calls)
            }
            // An explicit argument must bypass both a missing default and the wrong receiver.
            Kronos.dataSource = { error("Unexpected global route") }
            with(com.kotlinorm.beans.parser.NoneDataSourceWrapper) {
                assertEquals("Ada", ComplexCustomer().select().where { it.id == 1 }.first(wrapper).name)
                with(wrapper) { assertEquals("Ada", tenantCustomer().name) }
            }
            // Resolve the tenant before scheduling. No request state exists on the worker.
            val tenant = wrapper
            CompletableFuture.runAsync {
                with(tenant) {
                    checkContextReads()
                    checkContextWrites()
                }
            }.join()
        } finally {
            Kronos.dataSource = previous
        }
    }

    /**
     * Exercise ordinary, typed, mapped and constructor terminals. The failing global
     * route also detects a lost connector between query planning and task execution.
     */
    context(_: KronosConnector)
    private fun checkContextReads() {
        val query = ComplexCustomer().select().where { it.id == 1 }
        assertEquals("Ada", query.toList().single().name)
        assertEquals(1, query.toMapList().size)
        assertEquals("Ada", query.build().first<ComplexCustomer>().name)
        assertEquals("Ada", query.page(1, 2).withTotal().toList().records.single().name)
        // The compiler must preserve the target descriptor for reified context overloads.
        val scalar = ComplexCustomer().select { it.name }.where { it.id == 1 }
        assertEquals(listOf("Ada"), scalar.toList<String>())
        assertEquals("Ada", scalar.firstOrNull<String>())
        assertEquals("Ada", scalar.first { row -> row.get<String>(1) })
        val dto = ComplexCustomer().select { CustomerLabel(it.id, it.name) }.where { it.id == 1 }
        assertEquals(CustomerLabel(1, "Ada"), dto.first())
        val other = ComplexCustomer().select().where { it.id == 2 }
        assertEquals(2, (query unionAll other).toList().size)
    }

    /**
     * Check both direct actions and separately built tasks inside one transaction.
     * The synthetic customer is removed before commit so later checks see the original data.
     */
    context(_: KronosConnector)
    private fun checkContextWrites() {
        val changed = Kronos.transact {
            val customer = ComplexCustomer(id = 901, name = "Tenant", archived = 0)
            customer.insert().execute()
            // Building a task and executing it are independent context lookups.
            val task = customer.update().set { it.name = "Updated" }.by { it.id }.build()
            task.execute()
            val updated = ComplexCustomer().select().where { it.id == 901 }.first().name
            customer.delete().by { it.id }.execute()
            updated
        }
        assertEquals("Updated", changed)
    }

    private data class CustomerLabel(val id: Int?, val displayName: String?, val suffix: String = "!")

    /**
     * Exercise the JDBC cursor, including the distinction between a SQL NULL column and
     * an absent row. The class is immutable and has no entity registration or factory.
     */
    @Test
    fun constructorProjectionReadsOnlyExplicitArguments() {
        recreateComplexTables()
        val query = ComplexCustomer().select { CustomerLabel(it.id, it.name) }
            .where { it.id == 1 }
        val labels: List<CustomerLabel> = query.toList()
        assertEquals(listOf(CustomerLabel(1, "Ada")), labels)

        // SQL order follows argument order, while Kotlin binds reordered names to the correct slots.
        val reversed = ComplexCustomer().select { CustomerLabel(displayName = it.name, id = it.id) }
            .where { it.id == 1 }.first()
        assertEquals(labels.single(), reversed)
        val missing = ComplexCustomer().select { CustomerLabel(it.id, it.name) }
            .where { it.id == 9999 }.firstOrNull()
        assertEquals(null, missing)
    }

    /**
     * A wrapper can decorate a generated mapper. Retaining that public row must
     * never allow access to a later customer, including after JDBC closes.
     */
    @Test
    fun decoratedConstructorKeepsRowLifetime() {
        recreateComplexTables()
        val delegate = wrapper as KronosRowMappingDataSourceWrapper
        var last: KronosRow? = null
        val decorated = object : KronosRowMappingDataSourceWrapper by delegate {
            override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> =
                delegate.toList(task) { row ->
                    last?.let { previous -> assertFailsWith<IllegalStateException> { previous.get<Int?>(1) } }
                    last = row
                    mapper(row)
                }
        }
        val query = ComplexCustomer().select { CustomerLabel(it.id, it.name) }
            .where { it.id <= 4 }.orderBy { it.id }
        val expected = listOf(
            CustomerLabel(1, "Ada"), CustomerLabel(2, "Grace"),
            CustomerLabel(3, "Linus"), CustomerLabel(4, null)
        )
        assertEquals(expected, query.toList(decorated))
        assertFailsWith<IllegalStateException> { requireNotNull(last).rowNumber }
        assertEquals(expected, query.toList(wrapper))
    }

    private class CheckedCustomer(val id: Int?) {
        init {
            check(id != 2) { "Rejected customer 2" }
        }
    }

    /** A constructor failure on the second row must leave a fresh execution usable. */
    @Test
    fun failedConstructorDoesNotLeakRowState() {
        recreateComplexTables()
        val query = ComplexCustomer().select { CheckedCustomer(it.id) }.orderBy { it.id }
        val failure = assertFails { query.toList(wrapper) }
        assertTrue(generateSequence(failure) { it.cause }.any { it.message == "Rejected customer 2" })
        assertEquals(listOf(1), query.where { it.id == 1 }.toList(wrapper).map { it.id })
    }

    /**
     * Customers 1 and 2 have multiple invoices. Customer 4 has no open invoice and the extra
     * customer has none at all. Both missing cases must preserve the customer.
     */
    @Test
    fun scalarFirstOrNullAndFindKeepOuterRowsAndReturnNullableValues() {
        recreateComplexTables()

        // Distinguish an empty source from a nonempty source with no matching status.
        ComplexCustomer(id = 99, name = "No invoices").insert().execute()
        val original = Kronos.dataSource
        val counter = ScalarQueryCounter(wrapper as KronosRowMappingDataSourceWrapper)
        // An eager inner terminal uses the default wrapper, so install the counter before construction.
        Kronos.dataSource = { counter }
        try {
            verifyScalarTerminals(counter)
        } finally {
            Kronos.dataSource = original
        }
    }

    /**
     * Both scalar expressions share the same outer SELECT. Count JDBC calls before and
     * after each terminal independently, including the live KronosRow mapper overloads.
     * Read the full lists first because first() can narrow a query to a single row.
     */
    private fun verifyScalarTerminals(counter: ScalarQueryCounter) {
        val query = ComplexCustomer().select { customer ->
            [
                customer.id,
                ComplexInvoice()
                    .select { it.note }
                    .where { it.customerId == customer.id }
                    .orderByDesc { it.id }
                    .firstOrNull() to "latestNote",
                ComplexInvoice()
                    .select { it.status }
                    .where { it.customerId == customer.id }
                    .find { it.status == COMPLEX_OPEN_STATUS } to "openStatus",
            ]
        }.where { it.id in listOf(1, 2, 4, 99) }.orderBy { it.id }
        assertEquals(0, counter.reads, "Building a projection must not execute either subquery")

        val rows = counter.once { query.toList() }
        assertEquals(listOf(1, 2, 4, 99), rows.map { it.id })
        val notes = listOf("upsell", "followup", "manual", null)
        assertEquals(notes, rows.map { it.latestNote })
        assertEquals(listOf(COMPLEX_OPEN_STATUS, COMPLEX_OPEN_STATUS, null, null), rows.map { it.openStatus })

        // Distinguish nullable scalar values from an absent outer row on the mapper path.
        val mapped = counter.once { query.toList { row: KronosRow -> row.get<String?>("latestNote") } }
        assertEquals(notes, mapped)
        assertEquals("upsell", counter.once { query.first().latestNote })
        assertEquals(COMPLEX_OPEN_STATUS, counter.once { query.firstOrNull()?.openStatus })
        assertEquals("upsell", counter.once { query.first { row: KronosRow -> row.get<String?>("latestNote") } })
        assertEquals(COMPLEX_OPEN_STATUS, counter.once {
            query.firstOrNull { row: KronosRow -> row.get<Int?>("openStatus") }
        })
    }

    /**
     * A payment id is non-null in its own table but nullable on the right of LEFT JOIN.
     * Keep a matched row, a null/null pair and a null/value pair to distinguish Kotlin
     * inequality from an ordinary SQL comparison that would drop both unmatched rows.
     */
    @Test
    fun leftJoinExtendsNonNullColumnsBeforeWhereAndCase() {
        requireDatabaseAvailable()
        configureKronos()
        wrapper.schema {
            dropTable(ComplexInvoice())
            dropTable(ComplexCustomer())
            dropTable(OuterPayment())
            createTable(ComplexCustomer())
            createTable(OuterPayment())
        }
        ComplexCustomer(id = 1, age = 1).insert().execute()
        ComplexCustomer(id = 2).insert().execute()
        ComplexCustomer(id = 3, age = 3).insert().execute()
        OuterPayment(id = 1).insert().execute()

        // Both missing payments survive id != 1 even though their declared id type is Int.
        val rows = ComplexCustomer().join(OuterPayment()) { customer, payment ->
            leftJoin { customer.id == payment.id }
                .select {
                    [
                        customer.id,
                        payment.id.alias("paymentId"),
                        (payment.id == customer.age).alias("sameAge"),
                        (customer.age != payment.id).alias("otherAge"),
                        (if (payment.id == customer.age) 1 else 0).alias("sameValue"),
                    ]
                }
                .where { payment.id != 1 }
                .orderBy { customer.id }
        }.toList()
        assertEquals(listOf(2, 3), rows.map { it.id })
        assertEquals(listOf<Int?>(null, null), rows.map { it.paymentId })
        assertEquals(listOf(1, 0), rows.map { it.sameValue })
        assertEquals(listOf(true, false), rows.map { it.sameAge })
        assertEquals(listOf(false, true), rows.map { it.otherAge })
        checkOuterJoinPredicates()
        checkJoinedConstructorProjection()
    }

    private data class CustomerPayment(val customerId: Int?, val paymentId: Int?)

    /**
     * Both tables expose an id. Positional mapping must not confuse their names or
     * apply the non-null schema type to the absent right side of a left join.
     */
    private fun checkJoinedConstructorProjection() {
        val query = ComplexCustomer().join(OuterPayment()) { customer, payment ->
            leftJoin { customer.id == payment.id }
                .select { CustomerPayment(customer.id, payment.id) }
                .where { customer.id <= 3 }
                .orderByDesc { customer.id }
        }
        assertEquals(
            listOf(CustomerPayment(3, null), CustomerPayment(2, null), CustomerPayment(1, 1)),
            query.toList()
        )
        // The first row exists even though its right-hand key is SQL NULL.
        assertEquals(CustomerPayment(3, null), query.first())
    }

    /**
     * Store the joined source before selecting. The matched row and the row where
     * both operands are null compare equal, while only the third row compares unequal.
     */
    private fun checkOuterJoinPredicates() {
        val equal = ComplexCustomer().join(OuterPayment()) { customer, payment ->
            val source = leftJoin { customer.id == payment.id }
            source.select { customer.id }.where { payment.id == customer.age }.orderBy { customer.id }
        }.toList<Int>()
        // Reverse the operands to check null extension independently of expression order.
        val different = ComplexCustomer().join(OuterPayment()) { customer, payment ->
            val source = leftJoin { customer.id == payment.id }
            source.select { customer.id }.where { customer.age != payment.id }.orderBy { customer.id }
        }.toList<Int>()
        assertEquals(listOf(1, 2), equal)
        assertEquals(listOf(3), different)
    }

    /**
     * Compare the full Kotlin truth table against stored SQL values, including both
     * one-sided nulls. Reuse the same rows for filtering, projection and mutation so
     * interpreting UNKNOWN as false in any one of those paths is observable.
     */
    @Test
    fun nullableEqualityMatchesKotlinInPredicatesAndCaseBranches() {
        requireDatabaseAvailable()
        configureKronos()
        wrapper.schema {
            dropTable(ComplexInvoice())
            dropTable(ComplexCustomer())
            createTable(ComplexCustomer())
        }
        val pairs = listOf(null to null, null to 1, 1 to null, 1 to 1, 1 to 2)
        pairs.forEachIndexed { index, (a, b) ->
            ComplexCustomer(id = index + 1, age = a, score = b).insert().execute()
        }

        // Compare column predicates before changing any values.
        val equal = ComplexCustomer().select { it.id }.where { it.age == it.score }.orderBy { it.id }.toList<Int>()
        val different = ComplexCustomer().select { it.id }.where { it.age != it.score }.orderBy { it.id }.toList<Int>()
        assertEquals(listOf(1, 4), equal)
        assertEquals(listOf(2, 3, 5), different)
        checkNullableParameters(null, listOf(1, 2), listOf(3, 4, 5))
        checkNullableParameters(1, listOf(3, 4, 5), listOf(1, 2))
        checkNullableParameters(2, emptyList(), listOf(1, 2, 3, 4, 5))
        checkNullableProjections(pairs)
        checkRangeBranches(pairs)
        checkSafeComparisons(pairs, null)
        checkSafeComparisons(pairs, 1)
        checkNullableAssignments()
    }

    /**
     * Verify closed ranges in both Kotlin control-flow forms on the same five rows.
     * The score includes null, both inclusive endpoints and a repeated lower endpoint.
     */
    private fun checkRangeBranches(pairs: List<Pair<Int?, Int?>>) {
        val rows = ComplexCustomer().select {
            [
                it.id,
                (when (it.score ?: 0) {
                    in 1..2 -> 1
                    else -> 0
                }).alias("insideRange"),
                (if ((it.score ?: 0) !in 1..2) 1 else 0).alias("outsideRange"),
            ]
        }.orderBy { it.id }.toList()
        // Kotlin computes the expected values independently of the SQL renderer.
        val expected = pairs.map { (_, score) -> if ((score ?: 0) in 1..2) 1 else 0 }
        assertEquals(expected, rows.map { it.insideRange })
        assertEquals(expected.map { 1 - it }, rows.map { it.outsideRange })
    }

    /**
     * A captured null is a filter value. With a non-null parameter, inequality must
     * include missing columns. Reverse both expressions in the projection so the
     * same truth table checks WHERE and scalar Boolean rendering independently.
     */
    private fun checkNullableParameters(value: Int?, equal: List<Int>, different: List<Int>) {
        val same = ComplexCustomer().where { it.age == value }.orderBy { it.id }.toList().map { it.id }
        val other = ComplexCustomer().where { it.age != value }.orderBy { it.id }.toList().map { it.id }
        assertEquals(equal, same)
        assertEquals(different, other)

        // A SQL UNKNOWN would disappear in WHERE or become null in the projected row.
        val rows = ComplexCustomer().select {
            [it.id, (value == it.age).alias("sameAge"), (value != it.age).alias("otherAge")]
        }.orderBy { it.id }.toList()
        assertEquals(rows.map { it.id in equal }, rows.map { it.sameAge })
        assertEquals(rows.map { it.id in different }, rows.map { it.otherAge })
    }

    /**
     * Read both direct Boolean aliases and an explicit numeric CASE. The result mapper
     * must decode flags returned as numbers on drivers without scalar SQL Booleans.
     */
    private fun checkNullableProjections(pairs: List<Pair<Int?, Int?>>) {
        val rows = ComplexCustomer().select {
            [
                it.id,
                (it.age == it.score).alias("equalValues"),
                (it.age != it.score).alias("differentValues"),
                (if (it.age == it.score) 1 else 0).alias("sameValue"),
                (if (it.age != it.score) 1 else 0).alias("otherValue"),
            ]
        }.orderBy { it.id }.toList()
        // Derive expectations from the Kotlin operands rather than a second SQL comparison.
        assertEquals(pairs.map { (a, b) -> a == b }, rows.map { it.equalValues })
        assertEquals(pairs.map { (a, b) -> a != b }, rows.map { it.differentValues })
        assertEquals(listOf(1, 0, 0, 1, 0), rows.map { it.sameValue })
        assertEquals(listOf(0, 1, 1, 0, 1), rows.map { it.otherValue })
    }

    /**
     * A null receiver skips let and yields null, even when the argument is null too.
     * When let runs, a missing argument instead compares unequal. Exercise both the
     * value returned by SELECT and the rows retained by the same nullable predicate.
     */
    private fun checkSafeComparisons(pairs: List<Pair<Int?, Int?>>, value: Int?) {
        val rows = ComplexCustomer().select { row ->
            [
                row.id,
                row.age?.let { age -> age == value }.alias("sameAge"),
                row.age?.let { age -> age != value }.alias("otherAge"),
                row.age?.let { age -> age != row.score }.alias("otherScore"),
            ]
        }.orderBy { it.id }.toList()
        val equal = pairs.map { (age, _) -> age?.let { it == value } }
        val different = pairs.map { (age, _) -> age?.let { it != value } }
        assertEquals(equal, rows.map { it.sameAge })
        assertEquals(different, rows.map { it.otherAge })
        assertEquals(pairs.map { (age, score) -> age?.let { it != score } }, rows.map { it.otherScore })

        // SQL WHERE includes true only. The two skipped receivers must stay excluded.
        val filtered = ComplexCustomer().select { it.id }
            .where { row -> row.age?.let { age -> age != value } }.orderBy { it.id }.toList<Int>()
        assertEquals(different.mapIndexedNotNull { index, keep -> if (keep == true) index + 1 else null }, filtered)
    }

    /**
     * Evaluate both operators for every stored pair. Reuse the flag only after reading
     * the first result so neither UPDATE can conceal incorrect handling of null operands.
     */
    private fun checkNullableAssignments() {
        ComplexCustomer().where { it.id in listOf(1, 2, 3, 4, 5) }.update {
            it.archived = if (it.age == it.score) 1 else 0
        }.execute()
        val equalFlags = ComplexCustomer().select { it.archived }.orderBy { it.id }.toList<Int>()
        assertEquals(listOf(1, 0, 0, 1, 0), equalFlags)

        // Neither operand is modified, so the second set of flags is the exact complement.
        ComplexCustomer().where { it.id in listOf(1, 2, 3, 4, 5) }.update {
            it.archived = if (it.age != it.score) 1 else 0
        }.execute()
        val flags = ComplexCustomer().select { it.archived }.orderBy { it.id }.toList<Int>()
        assertEquals(listOf(0, 1, 1, 0, 1), flags)
    }

    @Test
    fun nestedWhereNoValueNullRangeAndMembershipPredicatesExecuteAgainstRealDatabase() {
        recreateComplexTables()

        val optionalTier: String? = null
        val rows = ComplexCustomer()
            .select { [it.id, it.name, it.tier, it.age, it.score, it.region] }
            .where {
                ((((it.score between 70..100) && (it.tier in listOf("gold", "silver"))) || it.name.isNull) &&
                    (it.id !in listOf(5, 99)))
            }
            .where { (it.tier == optionalTier).takeIf(optionalTier != null) }
            .where { (it.region != "APAC") || it.name.isNull }
            .where { it.age notBetween 18..25 }
            .orderBy { it.id.asc() }
            .toList<ComplexCustomerRow>()

        assertEquals(listOf(1, 2, 4), rows.map { it.id })
        assertEquals(listOf("Ada", "Grace", null), rows.map { it.name })
        assertEquals(listOf("gold", "silver", "gold"), rows.map { it.tier })
        assertEquals(listOf(31, 42, 35), rows.map { it.age })
        assertEquals(listOf(91, 76, 40), rows.map { it.score })
        assertEquals(listOf("NA", "EU", "APAC"), rows.map { it.region })

        val targetRegion: String? = null
        val nullRegionIds = ComplexCustomer()
            .select { it.id }
            .where {
                if (targetRegion != null) {
                    it.region == targetRegion
                } else {
                    it.region.isNull
                }
            }
            .orderBy { it.id.asc() }
            .toList<Int>()

        assertEquals(listOf(3), nullRegionIds)
    }

    @Test
    fun falseNoValueStrategyShouldRenderDialectSafePredicateAgainstRealDatabase() {
        recreateComplexTables()

        val optionalTier: String? = null
        val falseStrategyIds = ComplexCustomer()
            .select { it.id }
            .where {
                if (optionalTier != null) {
                    it.tier == optionalTier
                } else {
                    false.asSql()
                }
            }
            .orderBy { it.id.asc() }
            .toList<Int>()

        assertEquals(emptyList(), falseStrategyIds)
    }

    @Test
    fun emptyInAndNotInCollectionsRenderDialectSafePredicatesAgainstRealDatabase() {
        recreateComplexTables()

        val emptyIds = emptyList<Int>()
        val inRows = ComplexCustomer()
            .select { it.id }
            .where { it.id in emptyIds }
            .orderBy { it.id.asc() }
            .toList<Int>()

        val notInRows = ComplexCustomer()
            .select { it.id }
            .where { it.id !in emptyIds }
            .orderBy { it.id.asc() }
            .toList<Int>()

        assertEquals(emptyList(), inRows)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7), notInRows)
    }

    @Test
    fun stringHelpersShouldEscapeLikeWildcardsExceptExplicitLikeAgainstRealDatabase() {
        recreateComplexTables()

        listOf(
            ComplexCustomer(id = 20, name = "literal%_mid", tier = "wild", archived = 0),
            ComplexCustomer(id = 21, name = "literalXYmid", tier = "wild", archived = 0),
            ComplexCustomer(id = 22, name = "prefix%_", tier = "wild", archived = 0),
            ComplexCustomer(id = 23, name = "%_suffix", tier = "wild", archived = 0),
        ).forEach { assertEquals(1, it.insert().execute().affectedRows) }

        val explicitLikeIds = ComplexCustomer()
            .select { it.id }
            .where { it.name like "literal%_mid" }
            .orderBy { it.id.asc() }
            .toList<Int>()
        assertEquals(listOf(20, 21), explicitLikeIds)

        val containsLiteralWildcardIds = ComplexCustomer()
            .select { it.id }
            .where { it.name.contains("%_") }
            .orderBy { it.id.asc() }
            .toList<Int>()
        assertEquals(listOf(20, 22, 23), containsLiteralWildcardIds)

        val startsWithLiteralWildcardIds = ComplexCustomer()
            .select { it.id }
            .where { it.name.startsWith("literal%_") }
            .orderBy { it.id.asc() }
            .toList<Int>()
        assertEquals(listOf(20), startsWithLiteralWildcardIds)

        val endsWithLiteralWildcardIds = ComplexCustomer()
            .select { it.id }
            .where { it.name.endsWith("%_mid") }
            .orderBy { it.id.asc() }
            .toList<Int>()
        assertEquals(listOf(20), endsWithLiteralWildcardIds)
    }

    @Test
    fun limitZeroReturnsEmptyRowsAgainstRealDatabase() {
        recreateComplexTables()

        val rows = ComplexCustomer()
            .select { it.id }
            .orderBy { it.id.asc() }
            .take(0)
            .toList<Int>()

        assertEquals(emptyList(), rows)
    }

    @Test
    fun cursorPaginationWithDuplicateSortKeyShouldNotDropTiedRowsAgainstRealDatabase() {
        recreateComplexTables()

        listOf(
            ComplexCustomer(id = 8, name = "Tie-A", tier = "silver", age = 20, score = 55, region = "EU", archived = 0),
            ComplexCustomer(id = 9, name = "Tie-B", tier = "silver", age = 21, score = 55, region = "EU", archived = 0),
        ).forEach { assertEquals(1, it.insert().execute().affectedRows) }

        val expectedIds = ComplexCustomer()
            .select { [it.id, it.score] }
            .where { it.archived == 0 }
            .orderBy { it.score.asc() }
            .toList<ComplexCustomerRow>()
            .map { it.id }
            .toSet()

        val seenIds = mutableSetOf<Int?>()
        var cursor: Cursor? = null
        var hasNext: Boolean
        do {
            val page = ComplexCustomer()
                .select { [it.id, it.score] }
                .where { it.archived == 0 }
                .orderBy { it.score.asc() }
                .cursor(pageSize = 2, after = cursor)
                .toList<ComplexCustomerRow>()

            hasNext = page.hasNext
            cursor = page.nextCursor
            seenIds += page.records.map { it.id }
        } while (hasNext)

        assertEquals(expectedIds, seenIds)
    }

    @Test
    fun cursorPaginationWithHiddenTieBreakerShouldStripInternalProjectionAgainstRealDatabase() {
        recreateComplexTables()

        listOf(
            ComplexCustomer(id = 8, name = "Tie-A", tier = "silver", age = 20, score = 55, region = "EU", archived = 0),
            ComplexCustomer(id = 9, name = "Tie-B", tier = "silver", age = 21, score = 55, region = "EU", archived = 0),
        ).forEach { assertEquals(1, it.insert().execute().affectedRows) }

        val expectedCount = ComplexCustomer()
            .select { it.id }
            .where { it.archived == 0 }
            .toList<Int>()
            .size

        val rows = mutableListOf<Map<String, Any?>>()
        var cursor: Cursor? = null
        var hasNext: Boolean
        do {
            val page = ComplexCustomer()
                .select { it.score }
                .where { it.archived == 0 }
                .orderBy { it.score.asc() }
                .cursor(pageSize = 2, after = cursor)
                .toMapList()

            hasNext = page.hasNext
            cursor = page.nextCursor
            rows += page.records
        } while (hasNext)

        assertEquals(expectedCount, rows.size)
        assertEquals(true, rows.all { row -> row.keys.none { it.startsWith("__kronos_cursor_") } })
    }

    @Test
    fun pageWithoutOrderByShouldHandleDialectRequirementsAgainstRealDatabase() {
        recreateComplexTables()

        val page = ComplexCustomer()
            .select { [it.id, it.name] }
            .page(pageIndex = 1, pageSize = 2)
            .withTotal()
            .toList<ComplexCustomerRow>()

        assertEquals(7, page.total)
        assertEquals(4, page.totalPages)
        assertEquals(2, page.records.size)
    }

    @Test
    fun projectionExclusionAliasesDtoAndScalarSubqueryMapExpectedValuesAgainstRealDatabase() {
        recreateComplexTables()

        val rows = ComplexCustomer()
            .select<ComplexCustomer, ComplexCustomerCard>(typeOf<ComplexCustomerCard>()) {
                [
                    it.id.alias("customerId"),
                    it.name.alias("displayName"),
                    it - listOf(it.id, it.name, it.archived),
                    ComplexInvoice()
                        .select { invoice -> invoice.amount }
                        .where { invoice -> invoice.customerId == it.id && invoice.status == COMPLEX_PAID_STATUS }
                        .take(1)
                        .alias("lastPaidAmount"),
                ]
            }
            .where { it.id in listOf(1, 2, 4) }
            .orderBy { it.id.asc() }
            .toList<ComplexCustomerCard>()

        assertEquals(
            listOf(
                ComplexCustomerCard(
                    customerId = 1,
                    displayName = "Ada",
                    tier = "gold",
                    age = 31,
                    score = 91,
                    region = "NA",
                    referrer = null,
                    lastPaidAmount = 120,
                ),
                ComplexCustomerCard(
                    customerId = 2,
                    displayName = "Grace",
                    tier = "silver",
                    age = 42,
                    score = 76,
                    region = "EU",
                    referrer = "Ada",
                    lastPaidAmount = 90,
                ),
                ComplexCustomerCard(
                    customerId = 4,
                    displayName = null,
                    tier = "gold",
                    age = 35,
                    score = 40,
                    region = "APAC",
                    referrer = "Grace",
                    lastPaidAmount = 70,
                ),
            ),
            rows,
        )
    }

    @Test
    fun derivedSourceCanBeStackedFilteredAndPagedAfterAliasingAgainstRealDatabase() {
        recreateComplexTables()

        val projectedCustomers = ComplexCustomer()
            .select {
                [
                    it.id.alias("customerId"),
                    it.name.alias("displayName"),
                    it.tier,
                    it.region,
                    it.score,
                    it.archived,
                ]
            }
            .where { it.archived == 0 }

        val optionalRegion: String? = null
        val page = projectedCustomers
            .select { [it.customerId, it.displayName, it.tier, it.region, it.score] }
            .where { it.score >= 70 }
            .where { (it.region == optionalRegion).takeIf(optionalRegion != null) }
            .where { it.tier !in listOf("bronze") }
            .orderBy { [it.score.desc(), it.customerId.asc()] }
            .page(pageIndex = 2, pageSize = 2)
            .withTotal()
            .toList<ComplexCustomerSearchRow>()

        assertEquals(3, page.total)
        assertEquals(2, page.totalPages)
        assertEquals(
            listOf(
                ComplexCustomerSearchRow(
                    customerId = 2,
                    displayName = "Grace",
                    tier = "silver",
                    region = "EU",
                    score = 76,
                ),
            ),
            page.records,
        )
    }

    @Test
    fun joinSubqueryAndCorrelatedExistsFiltersMapExpectedRowsAgainstRealDatabase() {
        recreateComplexTables()

        val customersWithLargePaidInvoices = ComplexInvoice()
            .select { it.customerId }
            .where { it.status == COMPLEX_PAID_STATUS && it.amount >= 70 }

        val rows = ComplexCustomer()
            .join(ComplexInvoice()) { customer, invoice ->
                innerJoin { customer.id == invoice.customerId }
                    .select {
                        [
                            customer.id.alias("customerId"),
                            customer.name.alias("customerName"),
                            invoice.amount.alias("openAmount"),
                            ComplexInvoice()
                                .select { paid -> paid.amount }
                                .where { paid -> paid.customerId == customer.id && paid.status == COMPLEX_PAID_STATUS }
                                .take(1)
                                .alias("paidAmount"),
                            invoice.channel,
                            invoice.status,
                        ]
                    }
                    .where { customer.archived == 0 }
                    .where { invoice.status == COMPLEX_OPEN_STATUS && invoice.note.notNull }
                    .where { customer.id in customersWithLargePaidInvoices }
                    .where {
                        exists(
                            ComplexInvoice()
                                .select()
                                .where { paid ->
                                    paid.customerId == customer.id &&
                                        paid.status == COMPLEX_PAID_STATUS &&
                                        paid.amount > invoice.amount
                                }
                        )
                    }
                    .orderBy { [customer.id.asc(), invoice.amount.desc()] }
            }
            .toList<ComplexJoinSubqueryRow>()

        assertEquals(
            listOf(
                ComplexJoinSubqueryRow(
                    customerId = 1,
                    customerName = "Ada",
                    openAmount = 20,
                    paidAmount = 120,
                    channel = "sales",
                    status = COMPLEX_OPEN_STATUS,
                ),
                ComplexJoinSubqueryRow(
                    customerId = 2,
                    customerName = "Grace",
                    openAmount = 15,
                    paidAmount = 90,
                    channel = "web",
                    status = COMPLEX_OPEN_STATUS,
                ),
                ComplexJoinSubqueryRow(
                    customerId = 7,
                    customerName = "Katherine",
                    openAmount = 40,
                    paidAmount = 110,
                    channel = "partner",
                    status = COMPLEX_OPEN_STATUS,
                ),
            ),
            rows,
        )
    }

    private fun recreateComplexTables() {
        requireDatabaseAvailable()
        configureKronos()
        wrapper.schema.dropTable(ComplexInvoice())
        wrapper.schema.dropTable(ComplexCustomer())
        wrapper.schema.createTable(ComplexCustomer())
        wrapper.schema.createTable(ComplexInvoice())
        seedComplexRows()
    }

    private fun seedComplexRows() {
        listOf(
            ComplexCustomer(id = 1, name = "Ada", tier = "gold", age = 31, score = 91, region = "NA", archived = 0),
            ComplexCustomer(
                id = 2,
                name = "Grace",
                tier = "silver",
                age = 42,
                score = 76,
                region = "EU",
                referrer = "Ada",
                archived = 0,
            ),
            ComplexCustomer(id = 3, name = "Linus", tier = "bronze", age = 28, score = 65, region = null, archived = 0),
            ComplexCustomer(
                id = 4,
                name = null,
                tier = "gold",
                age = 35,
                score = 40,
                region = "APAC",
                referrer = "Grace",
                archived = 0,
            ),
            ComplexCustomer(
                id = 5,
                name = "Alan",
                tier = "gold",
                age = 24,
                score = 88,
                region = "NA",
                referrer = "Ada",
                archived = 1,
            ),
            ComplexCustomer(
                id = 6,
                name = "Ken",
                tier = "silver",
                age = 19,
                score = 55,
                region = "EU",
                referrer = "Grace",
                archived = 0,
            ),
            ComplexCustomer(
                id = 7,
                name = "Katherine",
                tier = "platinum",
                age = 29,
                score = 84,
                region = "EU",
                referrer = "Ada",
                archived = 0,
            ),
        ).forEach { it.insert().execute() }

        listOf(
            ComplexInvoice(
                id = 101,
                customerId = 1,
                status = COMPLEX_PAID_STATUS,
                amount = 120,
                discount = 0,
                channel = "web",
                createdDay = 10,
                note = "annual",
            ),
            ComplexInvoice(
                id = 102,
                customerId = 1,
                status = COMPLEX_OPEN_STATUS,
                amount = 20,
                discount = 5,
                channel = "sales",
                createdDay = 11,
                note = "upsell",
            ),
            ComplexInvoice(
                id = 103,
                customerId = 2,
                status = COMPLEX_PAID_STATUS,
                amount = 90,
                discount = 10,
                channel = "web",
                createdDay = 12,
                note = "annual",
            ),
            ComplexInvoice(
                id = 104,
                customerId = 3,
                status = COMPLEX_OPEN_STATUS,
                amount = 30,
                channel = "partner",
                createdDay = 13,
                note = null,
            ),
            ComplexInvoice(
                id = 105,
                customerId = 4,
                status = COMPLEX_PAID_STATUS,
                amount = 70,
                discount = 0,
                channel = "sales",
                createdDay = 14,
                note = "manual",
            ),
            ComplexInvoice(
                id = 106,
                customerId = 2,
                status = COMPLEX_OPEN_STATUS,
                amount = 15,
                channel = "web",
                createdDay = 15,
                note = "followup",
            ),
            ComplexInvoice(
                id = 107,
                customerId = 5,
                status = COMPLEX_PAID_STATUS,
                amount = 200,
                discount = 20,
                channel = "enterprise",
                createdDay = 16,
                note = "archived",
            ),
            ComplexInvoice(
                id = 108,
                customerId = 7,
                status = COMPLEX_PAID_STATUS,
                amount = 110,
                discount = 0,
                channel = "web",
                createdDay = 17,
                note = "annual",
            ),
            ComplexInvoice(
                id = 109,
                customerId = 7,
                status = COMPLEX_OPEN_STATUS,
                amount = 40,
                discount = 5,
                channel = "partner",
                createdDay = 18,
                note = "expansion",
            ),
            ComplexInvoice(
                id = 110,
                customerId = 6,
                status = COMPLEX_CANCELLED_STATUS,
                amount = 55,
                discount = 0,
                channel = "web",
                createdDay = 19,
                note = "cancelled",
            ),
        ).forEach { it.insert().execute() }
    }
}

/** Count real delegate reads for both typed results and live row mappers. */
private class ScalarQueryCounter(
    private val delegate: KronosRowMappingDataSourceWrapper,
) : KronosRowMappingDataSourceWrapper by delegate {
    var reads = 0
        private set

    fun <T> once(execute: () -> T): T {
        val before = reads
        val result = execute()
        assertEquals(before + 1, reads, "Each terminal must execute exactly one outer query")
        return result
    }

    override fun toList(task: KAtomicQueryTask): List<Any?> {
        reads++
        return delegate.toList(task)
    }

    override fun first(task: KAtomicQueryTask): Any? {
        reads++
        return delegate.first(task)
    }

    override fun <T> toList(task: KAtomicQueryTask, mapper: (KronosRow) -> T): List<T> {
        reads++
        return delegate.toList(task, mapper)
    }

    override fun <T> first(task: KAtomicQueryTask, mapper: (KronosRow) -> T): KronosRowFirstResult<T> {
        reads++
        return delegate.first(task, mapper)
    }
}
