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
    INSERT_COLUMN("compiledInsertColumn"),
    INSERT_SLOT("compiledInsertSlot"),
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
    PROJECT_EXPRESSION("compiledProjectExpression"),
    NAMED_EXPRESSION("compiledNamedExpression"),
    PROJECT_COLUMN("compiledProjectColumn"),
    PROJECT_PAIR("compiledProjectPair"),
    PROJECT_FIELD("compiledProjectField"),
    PROJECT_FUNCTION("compiledProjectFunction"),
    PROJECT_NULLARY_FUNCTION("compiledProjectNullaryFunction"),
    SORT_COLUMN("compiledSortColumn"),
    SORT_FUNCTION("compiledSortFunction"),
    PROJECT_VALUE("compiledProjectValue"),
    CONSTRUCTOR_VALUE("compiledConstructorValue"),
    CONSTRUCTOR_INT("compiledConstructorInt"),
    CONSTRUCTOR_NULLABLE_INT("compiledConstructorNullableInt"),
    CONSTRUCTOR_LONG("compiledConstructorLong"),
    CONSTRUCTOR_NULLABLE_LONG("compiledConstructorNullableLong"),
    CONSTRUCTOR_STRING("compiledConstructorString"),
    CONSTRUCTOR_NULLABLE_STRING("compiledConstructorNullableString"),
    FILTER("compiledFilter"),
    SCALAR_COMPARISON("compiledScalarComparison"),
    COLUMN_COMPARISON("compiledColumnComparison"),
    COLUMN_FILTER("compiledColumnFilter"),
    COLUMN_OPERAND("compiledColumnOperand"),
    COLUMN_PAIR_FILTER("compiledColumnPairFilter"),
    FIELD_FILTER("compiledFieldFilter"),
    LOGICAL_FILTER("compiledLogicalFilter"),
    INT_SOURCE("compiledIntSource"),
    LONG_SOURCE("compiledLongSource"),
    STRING_SOURCE("compiledStringSource"),
    BOOLEAN_SOURCE("compiledBooleanSource"),
    SET_SLOT("compiledSetSlot"),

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
    CACHED_BINARY("compiledCachedBinary"),
    CACHED_BETWEEN("compiledCachedBetween"),
    CACHED_CASE("compiledCachedCase"),
    FUNCTION("compiledFunction"),
    CACHED_FUNCTION("compiledCachedFunction"),
    PROJECTION_SLOT("compiledProjectionSlot"),
    PROJECTION_SITE("compiledProjectionSite"),
    MODIFIED_FUNCTION("compiledModifiedFunction"),
    MODIFIERS("compiledModifiers"),
    MODIFIER_ITEM("compiledModifierItem"),
    MODIFIER_PREDICATE("compiledModifierPredicate"),
    AGGREGATE_CONDITION("compiledAggregateCondition"),

    PREDICATE("compiledPredicate"),
    CACHED_PREDICATE("compiledCachedPredicate"),
    LOGICAL_PREDICATE("compiledLogicalPredicate"),
    FIELD_MEMBERSHIP("compiledFieldMembership"),
    FIELD_COMPARISON("compiledFieldComparison"),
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
