package com.monroeworld.dirduo

import com.monroeworld.dirduo.update.*
import org.junit.Assert.*
import org.junit.Test

class UpdateTest {
    private fun v(s: String) = Version.of(s)!!

    @Test fun order() {
        val l = listOf("0.0.9", "0.1.0-alpha", "0.1.0-beta", "0.1.0-beta.2", "0.1.0-beta.10", "0.1.0-rc.1", "0.1.0", "0.1.1", "0.2.0-beta.1", "0.10.0", "1.0.0")
        for (i in l.indices) for (j in l.indices) assertEquals("${l[i]} and ${l[j]}", i.compareTo(j), v(l[i]).compareTo(v(l[j])).coerceIn(-1, 1))
        for (bad in listOf("", "1", "1.2", "v1.2.3", "1.2.3-", "1.2.3/../x", "1.2.3-a..b", "1.2.3\n", "99999999999.1.1")) assertNull(bad, Version.of(bad))
    }

    @Test fun picksTheNewestCompleteOne() {
        fun full(s: String, pre: Boolean = '-' in s, draft: Boolean = false) = Release("v$s", draft, pre, setOf("DirDuo-$s.apk", "SHA256SUMS.txt"))
        val l = listOf(Release("test-build", false, true, setOf("DirDuo-test.apk")), full("0.3.0", draft = true), Release("v0.2.1", false, false, setOf("SHA256SUMS.txt")),
            full("0.2.0-beta.2"), full("0.1.0"), full("0.1.0-beta.3"), full("0.1.5", pre = true))
        assertEquals("0.2.0-beta.2", newest(l, v("0.1.0-beta.3"), true)?.text)
        assertEquals("0.1.0", newest(l, v("0.1.0-beta.3"), false)?.text)
        assertNull(newest(l, v("0.1.0"), false))
        assertNull(newest(l, v("0.2.0-beta.2"), true))
    }
}
