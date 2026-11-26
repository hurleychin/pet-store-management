package com.petshop.module.petstore.qr;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 二维码编码器的结构校验（ticket #29 的降级路径靠它出图，出错了店员只会看到「扫不出来」）。
 *
 * <p>不拿第三方解码器做端到端比对（仓库不为测试引入依赖），改断言 ISO/IEC 18004 里**固定不变的**那些部分：</p>
 * <ul>
 *     <li>方阵尺寸 = 4×版本 + 17，左上/右上/左下三个定位图形必须是 7×7 同心方框 + 一圈浅色隔离带；</li>
 *     <li>横向/竖向定时图形在第 6 行/列，深浅交替；</li>
 *     <li>格式信息是「L 级 + 某个掩码号」的 BCH 码字，15 位按标准位序落在两个固定位置，两处必须一致；</li>
 *     <li>右下角固定深色模块存在。</li>
 * </ul>
 * 这些位置若写错，图**看起来仍然很像**二维码，但没有任何扫码器能读出来——所以值得为此写单测。
 */
class QrCodeTest {

    /** 故意取一个和授权页地址同量级的字符串 */
    private static final String URL =
            "http://127.0.0.1:8123/pet-store/authorize?clientId=pet-store&state=0123456789abcdef0123456789abcdef";

    /** 定位图形 7×7 的标准形态：外框深、次圈浅、中心 3×3 深 */
    private static final int[][] FINDER = {
            {1, 1, 1, 1, 1, 1, 1},
            {1, 0, 0, 0, 0, 0, 1},
            {1, 0, 1, 1, 1, 0, 1},
            {1, 0, 1, 1, 1, 0, 1},
            {1, 0, 1, 1, 1, 0, 1},
            {1, 0, 0, 0, 0, 0, 1},
            {1, 1, 1, 1, 1, 1, 1}
    };

    @Test
    void testEncode_sizeIsVersionTimesFourPlusSeventeen() {
        boolean[][] modules = QrCode.encode(URL);

        int size = modules.length;
        assertEquals((size - 17) % 4, 0, "尺寸必须是 4×版本 + 17");
        assertTrue(size >= 21, "最小版本 1 是 21×21");
        for (boolean[] row : modules) {
            assertEquals(size, row.length, "方阵必须是正方形");
        }
    }

    @Test
    void testEncode_threeFinderPatterns() {
        boolean[][] m = QrCode.encode(URL);
        int size = m.length;

        assertFinder(m, 0, 0);
        assertFinder(m, size - 7, 0);
        assertFinder(m, 0, size - 7);
    }

    @Test
    void testEncode_timingPatternsAlternate() {
        boolean[][] m = QrCode.encode(URL);
        int size = m.length;

        for (int i = 8; i < size - 8; i++) {
            assertEquals(i % 2 == 0, m[6][i], "第 6 行是横向定时图形，第 " + i + " 列应为" + (i % 2 == 0));
            assertEquals(i % 2 == 0, m[i][6], "第 6 列是竖向定时图形，第 " + i + " 行应为" + (i % 2 == 0));
        }
    }

    @Test
    void testEncode_quietZoneAroundFinders() {
        boolean[][] m = QrCode.encode(URL);
        // 定位图形与数据区之间必须有一圈浅色（右侧/下方隔离带）
        for (int i = 0; i < 8; i++) {
            assertFalse(m[7][i], "左上定位图形右侧隔离带必须是浅色");
            assertFalse(m[i][7], "左上定位图形下方隔离带必须是浅色");
        }
    }

    /**
     * 格式信息：15 位按标准位序读两遍（左上组与另一组），必须相同，且最高 5 位必须是「L 级 + 掩码号」。
     * 这一条能抓住「纠错等级写错」「掩码位序写反」这两类看起来对、实际扫不出来的错误。
     */
    @Test
    void testEncode_formatBitsAreLevelLAndConsistent() {
        boolean[][] m = QrCode.encode(URL);
        int size = m.length;

        // 数组下标是 x、第二个下标是 y：左上副本第 i 位在 (x=8, y=i)
        int[] copy1 = new int[15];
        for (int i = 0; i <= 5; i++) {
            copy1[i] = m[8][i] ? 1 : 0;             // 模块坐标 (8, i)：数组第一维是 x
        }
        copy1[6] = m[8][7] ? 1 : 0;                 // 模块坐标 (8, 7)
        copy1[7] = m[8][8] ? 1 : 0;                 // 模块坐标 (8, 8)
        copy1[8] = m[7][8] ? 1 : 0;                 // 模块坐标 (7, 8)
        for (int i = 9; i < 15; i++) {
            copy1[i] = m[14 - i][8] ? 1 : 0;        // 模块坐标 (14-i, 8)
        }

        int[] copy2 = new int[15];
        for (int i = 0; i < 8; i++) {
            copy2[i] = m[size - 1 - i][8] ? 1 : 0;  // 模块坐标 (size-1-i, 8)
        }
        for (int i = 8; i < 15; i++) {
            copy2[i] = m[8][size - 15 + i] ? 1 : 0; // 模块坐标 (8, size-15+i)
        }

        for (int i = 0; i < 15; i++) {
            assertEquals(copy1[i], copy2[i], "格式信息两份副本第 " + i + " 位应一致");
        }
        // 15 位格式信息里，高 5 位是 纠错等级(2 位，第 14/13 位) + 掩码号(3 位，第 12/11/10 位)
        // 位序是「数据高位在 bit14」：bit14..bit10 = ecc(2) + mask(3)
        int eccLevel = copy1[14] << 1 | copy1[13];
        int mask = copy1[12] << 2 | copy1[11] << 1 | copy1[10];
        assertEquals(0b01, eccLevel, "纠错等级必须是 L（01）");
        assertTrue(mask >= 0 && mask <= 7, "掩码号必须在 0-7");
    }

    @Test
    void testEncode_darkModuleAtBottomRight() {
        boolean[][] m = QrCode.encode(URL);
        int size = m.length;
        assertTrue(m[size - 8][8], "右下角固定深色模块必须为深色");
    }

    @Test
    void testEncode_sameInputSameMatrix() {
        boolean[][] a = QrCode.encode(URL);
        boolean[][] b = QrCode.encode(URL);
        for (int y = 0; y < a.length; y++) {
            for (int x = 0; x < a.length; x++) {
                assertEquals(a[y][x], b[y][x], "同一输入必须产出同一图形（否则页面每次刷新图都变）");
            }
        }
    }

    @Test
    void testFits_rejectsTooLongContent() {
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            big.append('a');
        }
        assertFalse(QrCode.fits(300), "超过版本 10 的容量要能被识别，让页面降级为只给链接");
        // 版本 10（L 级，4 块 × 26 纠错码字）的字节模式容量是 239 个字符
        assertTrue(QrCode.fits(239), "版本 10（L 级）能放下 239 个字节");
        assertFalse(QrCode.fits(240), "240 字节就超了");
        assertTrue(QrCode.fits(17), "版本 1（L 级）能放下 17 个字节");
        assertFalse(QrCode.fits(1000), "远超容量也必须返回 false 而不是抛异常");
        assertTrue(QrCode.fits(URL.getBytes(java.nio.charset.StandardCharsets.UTF_8).length));
    }

    @Test
    void testSvg_containsQuietZoneAndPath() {
        String svg = QrSvg.toSvg(QrCode.encode(URL), 4, 4);

        assertTrue(svg.startsWith("<svg"), "必须是一段独立的 SVG");
        assertTrue(svg.contains("fill=\"#000\""), "深色模块用黑色填充");
        assertNotNull(QrSvg.toDataUri(URL, 4, 4), "页面用 data URI 内嵌，不需要外部资源");
        assertTrue(QrSvg.toDataUri(URL, 4, 4).startsWith("data:image/svg+xml;base64,"));
    }

    private static void assertFinder(boolean[][] m, int left, int top) {
        for (int dy = 0; dy < 7; dy++) {
            for (int dx = 0; dx < 7; dx++) {
                assertEquals(FINDER[dy][dx] == 1, m[top + dy][left + dx],
                        "定位图形 (" + (left + dx) + "," + (top + dy) + ") 画错了");
            }
        }
    }
}
