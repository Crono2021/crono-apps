package org.drinkless.tdlib

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TdApiJniFieldsTest {

    @Test
    fun tdApiPointAndStatisticalGraphExposeExpectedJniFields() {
        val pointX = TdApi.Point::class.java.getField("x")
        val pointY = TdApi.Point::class.java.getField("y")
        assertEquals(Double::class.javaPrimitiveType, pointX.type)
        assertEquals(Double::class.javaPrimitiveType, pointY.type)

        val graphX = TdApi.GetStatisticalGraph::class.java.getField("x")
        assertEquals(Long::class.javaPrimitiveType, graphX.type)

        val sqX = TdApi.TestSquareInt::class.java.getField("x")
        assertEquals(Int::class.javaPrimitiveType, sqX.type)
    }

    @Test
    fun noTdApiNestedClassHasJadxMangledFieldNames() {
        val mangled = mutableListOf<String>()
        val jadxFieldPattern = Regex("^f\\d+[A-Za-z_].*$")
        for (cls in TdApi::class.java.declaredClasses) {
            for (field in cls.declaredFields) {
                if (jadxFieldPattern.matches(field.name)) {
                    mangled.add("${cls.simpleName}.${field.name}")
                }
            }
        }
        assertTrue("Found JADX-mangled JNI fields in TdApi: $mangled", mangled.isEmpty())
    }
}
