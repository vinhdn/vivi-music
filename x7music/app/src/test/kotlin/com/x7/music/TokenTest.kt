package com.x7.music

import com.x7.music.data.Token
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TokenTest {
    private val copied = """
        ***INNERTUBE COOKIE*** =SID=a=b; SAPISID=x/y; PREF=tz=Asia.Saigon
        ***VISITOR DATA*** =Cgt%3D%3D
        ***DATASYNC ID*** =123
        ***ACCOUNT NAME*** =Tên
        ***ACCOUNT EMAIL*** =
        ***ACCOUNT CHANNEL HANDLE*** =@ten
    """.trimIndent()

    private fun check(text: String) = Token.parse(text)!!.run {
        assertEquals("SID=a=b; SAPISID=x/y; PREF=tz=Asia.Saigon", cookie)
        assertEquals("Cgt%3D%3D", visitorData)
        assertEquals("123", dataSyncId)
    }

    @Test fun readsWhatViviCopies() = check(copied)

    @Test fun lineBreaksMayBeLost() = check(copied.replace("\n", " "))

    @Test fun windowsLineBreaks() = check(copied.replace("\n", "\r\n"))

    @Test fun aCookieAloneIsEnough() = Token.parse(" SID=a; SAPISID=b\n")!!.run {
        assertEquals("SID=a; SAPISID=b", cookie)
        assertNull(dataSyncId)
    }

    @Test fun otherTextIsNoToken() {
        assertNull(Token.parse(""))
        assertNull(Token.parse("Bắc Kim Thang"))
        assertNull(Token.parse("***INNERTUBE COOKIE*** =\n***VISITOR DATA*** =SAPISID=x"))
        assertNull(Token.parse("__Secure-3PAPISID=x"))
    }
}
