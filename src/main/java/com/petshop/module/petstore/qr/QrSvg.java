package com.petshop.module.petstore.qr;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 二维码方阵 → SVG / data URI。
 *
 * <p>用 SVG 而不是 PNG：页面直接内嵌、缩放不失真、不用图片编码器（JDK 里那个 AWT 依赖桌面环境，
 * 店内电脑上不一定有）。整张图只是几条 {@code <rect>}，体积也只有几百字节。</p>
 */
public final class QrSvg {

    private QrSvg() {}

    /**
     * 生成 SVG 字符串。
     *
     * @param modules 方阵（{@code true} 为深色）
     * @param quietZone 静区宽度（像素），标准要求 4 个模块，页面上一律 4
     * @param scale 每个模块的像素边长
     */
    public static String toSvg(boolean[][] modules, int quietZone, int scale) {
        int count = modules.length;
        int dim = (count + quietZone * 2) * scale;
        StringBuilder sb = new StringBuilder(256 + count * count / 2);
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(dim)
                .append("\" height=\"").append(dim)
                .append("\" viewBox=\"0 0 ").append(dim).append(' ').append(dim)
                .append("\" shape-rendering=\"crispEdges\">");
        sb.append("<rect width=\"100%\" height=\"100%\" fill=\"#fff\"/>");
        sb.append("<path fill=\"#000\" d=\"");
        for (int y = 0; y < count; y++) {
            for (int x = 0; x < count; x++) {
                if (modules[y][x]) {
                    sb.append('M').append((x + quietZone) * scale).append(' ').append((y + quietZone) * scale)
                            .append('h').append(scale).append('v').append(scale)
                            .append('h').append(-scale).append('z');
                }
            }
        }
        sb.append("\"/></svg>");
        return sb.toString();
    }

    /** 生成可直接写进 {@code <img src>} 的 data URI；内容太长无法编码时返回 null（调用方降级为「只给链接」） */
    public static String toDataUri(String text, int quietZone, int scale) {
        try {
            return "data:image/svg+xml;base64," + base64(toSvg(QrCode.encode(text), quietZone, scale));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String base64(String value) {
        byte[] raw = value.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(raw, 0, raw.length);
        return java.util.Base64.getEncoder().encodeToString(out.toByteArray());
    }

}
