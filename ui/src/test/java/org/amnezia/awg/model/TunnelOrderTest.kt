package org.amnezia.awg.model

import org.amnezia.awg.databinding.Keyed
import org.amnezia.awg.databinding.ObservableSortedKeyedArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Ignore
import org.junit.Test

class TunnelOrderTest {
    private class Item(override val key: String) : Keyed<String>

    private fun list(vararg names: String) =
        ObservableSortedKeyedArrayList<String, Item>(TunnelComparator).apply { names.forEach { add(Item(it)) } }

    @Test
    fun tunnelsAreListedInNaturalOrderAndFoundByName() {
        val names = arrayOf("wg10", "wg2", "home", "wg1", "a")
        val list = list(*names)
        assertEquals(listOf("a", "home", "wg1", "wg2", "wg10"), list.map { it.key })
        names.forEach { assertEquals(it, list[it]?.key) }
    }

    @Ignore("BUG: names differing only in case compare as greater both ways, so one of them cannot be looked up")
    @Test
    fun namesDifferingOnlyInCaseAreBothFound() {
        val list = list("Home", "home")
        assertNotNull(list["Home"])
        assertNotNull(list["home"])
    }
}
