/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0 (the "License").
 */

import com.kotlinorm.interfaces.KPojo

class Small(var id: Int = 3, var text: String? = null) : KPojo
class OccupiedSmall

class Packed(
    var id: Int = 5,
    var title: String = "draft",
    var rank: Int = 1,
    var archived: Boolean = false,
    var note: String? = null,
    var tag: String = "last"
) : KPojo

interface ExportContract : KPojo
class Inherited(var id: Int = 1) : ExportContract
class Guarded(@Volatile var id: Int = 1) : KPojo

// These direct calls provide real receiver symbols and type arguments to the IR verifier.
private fun <T : KPojo> start(row: T, callback: Any?): T {
    check(callback == null)
    return row
}

private fun <T : KPojo> finish(row: T): T = row

private fun small(row: Small): Small { return finish(start(row, null)) }
private fun packed(row: Packed): Packed { return finish(start(row, null)) }
private fun inherited(row: Inherited): Inherited { return finish(start(row, null)) }
private fun guarded(row: Guarded): Guarded { return finish(start(row, null)) }

// The fixture extension replaces these bodies with calls to the generated JVM readers.
private fun firstSite(): String = error("missing first reader")
private fun lastSite(): String = error("missing last reader")
private fun nextSite(): String = error("missing overflow reader")

/**
 * The verifier restores the original exporter before code generation. Check
 * both snapshot layouts at runtime, including explicit nulls and fresh storage.
 */
fun box(): String {
    check(firstSite() == "first" && lastSite() == "last" && nextSite() == "overflow")
    val short = small(Small())
    val fields = short.toDataMap()
    check(fields == mapOf("id" to 3, "text" to null))
    fields["id"] = 0
    check(short.toDataMap()["id"] == 3)
    val row = packed(Packed())
    val original = row.toDataMap()
    check(original.keys.toList() == listOf("id", "title", "rank", "archived", "note", "tag"))
    row.note = "published"
    check(original.getValue("note") == null && row.toDataMap()["note"] == "published")
    check(inherited(Inherited(8)).toDataMap()["id"] == 8)
    check(guarded(Guarded(9)).toDataMap()["id"] == 9)
    return "OK"
}
