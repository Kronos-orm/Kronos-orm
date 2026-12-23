/*
 * Copyright 2022-2026 kronos-orm
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.kotlinorm.beans.parser

/**
 * A scalar parameter map may already store values in JDBC occurrence order.
 * Return an independent copy only for that exact layout. Returning null tells
 * the parser to resolve names normally, including repeated placeholders.
 */
internal interface OrderedSqlParameters {
    fun copyValuesInOrder(names: List<String>): Array<Any?>?
}
