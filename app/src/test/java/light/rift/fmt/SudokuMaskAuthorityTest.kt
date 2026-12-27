package light.rift.fmt

import light.rift.fmt.sudoku.isValidSudokuMaskAuthority
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * httpmask host 尺子（348 H3/M1）：与核心
 * validateMaskAuthority 共用同一张向量表（Go 侧
 * TestMaskAuthorityVectors），导入期与核心期判定不漂移。
 * 端口纯 ASCII 数字、方括号内只许 IPv6 字面量、裸 IPv6
 * 严格解析（旧版只查字符集，"1:2:3"/"[xyz::1]" 混过）。
 */
class SudokuMaskAuthorityTest {

    @Test
    fun validAuthorities() {
        for (host in listOf(
            "", "example.com", "example.com:443",
            "example.com:0443", "192.0.2.4", "192.0.2.4:8443",
            "2001:db8::4", "::1", "::", "1:2:3:4:5:6:7:8",
            "::ffff:192.0.2.4", "2001:db8:0:0:0:0:2:1",
            "[2001:db8::4]", "[2001:db8::4]:443", "[::1]:443",
            "a-b_c.example.com", "localhost",
        )) {
            assertTrue(host, isValidSudokuMaskAuthority(host))
        }
    }

    @Test
    fun invalidAuthorities() {
        for (host in listOf(
            "example.com:+443", "example.com:0",
            "example.com:65536", "example.com:",
            "example.com:https", "example.com:443x",
            "[example.com]", "[example.com]:443", "[192.0.2.4]",
            "[192.0.2.4]:443", "[xyz::1]",
            "[::ffff:999.0.2.4]", "1:2:3", "gggg::1",
            "12345::1", "1::2::3", "fe80::1%eth0", "[::1",
            "::1]", "exam ple.com", "example.com:٤٤٣", ":443",
            "example.com:-443", "1:2:3:4:5:6:7:8:9",
            "::ffff:192.0.2", "192.0.2.4:443:443",
        )) {
            assertFalse(host, isValidSudokuMaskAuthority(host))
        }
    }
}
