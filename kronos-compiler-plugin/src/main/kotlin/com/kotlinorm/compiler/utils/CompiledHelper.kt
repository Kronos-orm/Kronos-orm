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

package com.kotlinorm.compiler.utils

import org.jetbrains.kotlin.name.FqName

/** Core entry points emitted from resolved FIR DSL expressions. */
internal enum class CompiledHelper(nameInCore: String) {
    ALL("compiledAll"),
    INSERT("compiledInsert"),
    INSERT_ROW("compiledInsertRow"),
    REFERENCE("compiledReference"),
    COLLECT_REFERENCE("compiledCollectReference"),
    CASCADE_REFERENCE("compiledCascadeReference"),
    EXCEPT("compiledExcept"),
    SUBQUERY("compiledSubquery"),
    FIRST_OR_NULL_SUBQUERY("compiledFirstOrNullSubquery"),
    FIND_SUBQUERY("compiledFindSubquery"),
    SET("compiledSet"),
    ASSIGNMENT("compiledAssignment"),
    INCREMENT("compiledIncrement"),
    SORT("compiledSort"),
    PROJECT("compiledProject"),
    PROJECT_VALUE("compiledProjectValue"),
    CONSTRUCTOR_VALUE("compiledConstructorValue"),
    FILTER("compiledFilter"),

    COLUMN("compiledColumn"),
    RELATED_COLUMN("compiledRelatedColumn"),
    QUALIFIED_COLUMN("compiledQualifiedColumn"),
    CURRENT("compiledCurrent"),
    INCOMING("compiledIncoming"),
    INSERT_OUTPUT("compiledInsertOutput"),
    SOURCE_VALUE("compiledSourceValue"),
    BINARY("compiledBinary"),
    BETWEEN("compiledBetween"),
    CASE("compiledCase"),
    FUNCTION("compiledFunction"),
    MODIFIED_FUNCTION("compiledModifiedFunction"),
    MODIFIERS("compiledModifiers"),
    MODIFIER_ITEM("compiledModifierItem"),
    MODIFIER_PREDICATE("compiledModifierPredicate"),
    AGGREGATE_CONDITION("compiledAggregateCondition"),

    PREDICATE("compiledPredicate"),
    NEGATIVE_PREDICATE("compiledNegativePredicate"),
    FILTER_EQUALITY("compiledFilterEquality"),
    LET_COMPARISON("compiledLetComparison"),
    LET_PREDICATE("compiledLetPredicate"),
    ENTITY_EQUALITY("compiledEntityEquality"),
    ROW_CONDITION("compiledRowCondition"),
    TUPLE_MEMBERSHIP("compiledTupleMembership"),
    NATIVE_OPERAND("compiledNativeOperand"),
    RAW_CONDITION("compiledRawCondition"),
    EXISTS("compiledExists"),
    ITERABLE_CONDITION("compiledIterableCondition"),
    ELEMENT_MATCH("compiledElementMatch"),
    ELEMENT_GROUP("compiledElementGroup"),
    MAPPED_CONDITION("compiledMappedCondition");

    val fqName = FqName("com.kotlinorm.functions.$nameInCore")
}
