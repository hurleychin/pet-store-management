package com.petshop.module.petstore.qr;

import java.nio.charset.StandardCharsets;

/**
 * 极简二维码编码器（字节模式 + 纠错等级 L），只为「门店授权」降级路径服务：把授权页地址编码成二维码，
 * 让收银一体机上没有浏览器的店长用手机扫码打开。
 *
 * <p>为什么自己写：二维码库要么体积大（zxing ~500KB），要么要连 CDN（店内电脑常常没有外网，且项目约定不引 CDN）。
 * 这条路径只需要编码一个几百字符的 URL，用不到解码、也只需要一个纠错等级，实现量在两百行上下。</p>
 *
 * <p>算法照 ISO/IEC 18004 走：字节模式数据编码 → 分块 → RS 纠错 → 交织 → 画功能图形 → 8 种掩码里挑罚分最低的。
 * 只支持版本 1–10（最多 213 字节），授权页地址远小于这个长度。</p>
 *
 * <p>纯计算、无状态，任何一步失败都抛 {@link IllegalArgumentException}（调用方按「生成二维码失败」处理）。</p>
 */
public final class QrCode {

    /**
     * 纠错等级 L 的 2 位指示（ISO 18004 表 12：L=01），约 7% 冗余：屏幕/纸面扫码足够，容量最大、版本最低。
     *
     * <p>注意不是枚举序号 0——写成 0 等于声明 M 级，纠错码字数与格式信息全错，扫码器一个都读不出来。</p>
     */
    private static final int ECC_LEVEL_L = 0b01;
    /** 支持的最大版本（1–10），够放 213 字节（等级 L） */
    private static final int MAX_VERSION = 10;

    /**
     * 纠错等级 L 下，每个版本的「每块纠错码字数」与「总块数」：下标是版本号，0 号占位。
     *
     * <p>版本 1–10（L 级）的官方数据（ISO/IEC 18004 表 9，分块表）：</p>
     * <pre>
     * 版本   1  2  3  4  5  6  7  8  9 10
     * 块数   1  1  1  1  1  2  2  2  2  4   （L 级每个版本都只有一种块，不需要长短块交错）
     * 纠错   7 10 15 20 26 18 20 24 30 26
     * </pre>
     * <p>据此算出的字节模式容量 17/32/53/78/106/134/154/192/230/239（＋长度指示位），与官方表一致。</p>
     */
    private static final int[] ECC_PER_BLOCK = {-1, 7, 10, 15, 20, 26, 18, 20, 24, 30, 26};
    private static final int[] BLOCK_COUNT = {-1, 1, 1, 1, 1, 1, 2, 2, 2, 2, 4};

    private final int version;
    private final int size;
    private final boolean[][] modules;
    private final boolean[][] isFunction;

    private QrCode(int version) {
        this.version = version;
        this.size = version * 4 + 17;
        this.modules = new boolean[size][size];      // 行优先：[y][x]
        this.isFunction = new boolean[size][size];   // 同上：[y][x]

    }

    /** 编码文本（UTF-8 字节模式），返回方阵：{@code true} 表示深色 */
    public static boolean[][] encode(String text) {
        if (text == null) {
            throw new IllegalArgumentException("二维码内容为空");
        }
        return encode(text.getBytes(StandardCharsets.UTF_8));
    }

    /** 编码任意字节（授权页地址是 ASCII，UTF-8 只是兜底） */
    public static boolean[][] encode(byte[] data) {
        int version = pickVersion(data.length);
        QrCode qr = new QrCode(version);
        qr.drawFunctionPatterns();
        qr.drawCodewords(qr.buildCodewords(data));
        qr.applyBestMask();
        return qr.copyModules();
    }

    /** 防御性复制：内部方阵会在挑掩码的过程中反复翻转，不能把可变数组直接交给调用方 */
    private boolean[][] copyModules() {
        boolean[][] copy = new boolean[size][];
        for (int y = 0; y < size; y++) {
            copy[y] = modules[y].clone();
        }
        return copy;
    }

    /** 这个长度能否编码；不能时调用方提示「地址过长」而不是抛异常给页面 */
    public static boolean fits(int byteLength) {
        try {
            pickVersion(byteLength);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ==================== 版本与容量 ====================

    /** 挑最小的、装得下「数据 + 纠错」的版本（字节模式） */
    private static int pickVersion(int dataLength) {
        for (int v = 1; v <= MAX_VERSION; v++) {
            if (dataLength <= dataCapacityBytes(v)) {
                return v;
            }
        }
        throw new IllegalArgumentException("内容过长，超出版本 " + MAX_VERSION + " 的容量（L 级 "
                + dataCapacityBytes(MAX_VERSION) + " 字节）");
    }

    /**
     * 该版本在字节模式下能放多少个字符（L 级）：数据码字数先扣掉「4 位模式 + 8/16 位长度 + 最多 7 位终止符」。
     *
     * <p>扣完终止符再除以 8 才是能放满的最多字符数——不扣的话 213 这个边界会算成 214，最后一个字符直接越界。</p>
     */
    private static int dataCapacityBytes(int version) {
        int dataCodewords = rawDataModules(version) / 8 - ECC_PER_BLOCK[version] * BLOCK_COUNT[version];
        int lengthBits = version <= 9 ? 8 : 16;
        return (dataCodewords * 8 - 4 - lengthBits) / 8;
    }

    /** 该版本可放数据+纠错的位总数（去掉功能图形的面积） */
    private static int rawDataModules(int version) {
        int result = (16 * version + 128) * version + 64;
        if (version >= 2) {
            int numAlign = version / 7 + 2;
            result -= (25 * numAlign - 10) * numAlign - 55;
            if (version >= 7) {
                result -= 36; // 版本信息区
            }
        }
        return result;
    }

    // ==================== 码字 ====================

    /** 数据位 + 纠错位，按块交织成一维码字序列 */
    private byte[] buildCodewords(byte[] data) {
        int dataCodewords = rawDataModules(version) / 8 - ECC_PER_BLOCK[version] * BLOCK_COUNT[version];
        BitBuffer bits = new BitBuffer(dataCodewords * 8 + 8);
        bits.append(0b0100, 4); // 字节模式
        bits.append(data.length, version <= 9 ? 8 : 16);
        for (byte b : data) {
            bits.append(b & 0xFF, 8);
        }
        int capacityBits = dataCodewords * 8;
        // 终止符最多 4 位；剩余空间不足 4 位时补满即可（放满容量时这里就是 0 位）
        bits.append(0, Math.min(4, Math.max(0, capacityBits - bits.length())));
        if (bits.length() < capacityBits) {
            bits.append(0, Math.min((8 - bits.length() % 8) % 8, capacityBits - bits.length()));
        }
        // 补齐：0xEC / 0x11 交替，直到填满数据码字
        for (int pad = 0xEC; bits.length() < capacityBits; pad ^= 0xEC ^ 0x11) {
            bits.append(pad, 8);
        }

        byte[] dataBytes = bits.toBytes();
        int blockCount = BLOCK_COUNT[version];
        int eccPerBlock = ECC_PER_BLOCK[version];
        int rawCodewords = rawDataModules(version) / 8;
        int numShortBlocks = blockCount - rawCodewords % blockCount;
        int shortBlockLen = rawCodewords / blockCount;

        byte[][] dataBlocks = new byte[blockCount][];
        byte[][] eccBlocks = new byte[blockCount][];
        for (int i = 0, k = 0; i < blockCount; i++) {
            int len = shortBlockLen - eccPerBlock + (i < numShortBlocks ? 0 : 1);
            dataBlocks[i] = new byte[len];
            System.arraycopy(dataBytes, k, dataBlocks[i], 0, len);
            k += len;
            eccBlocks[i] = reedSolomon(dataBlocks[i], eccPerBlock);
        }

        byte[] result = new byte[rawCodewords];
        int pos = 0;
        for (int i = 0; i <= shortBlockLen - eccPerBlock; i++) {
            for (int j = 0; j < blockCount; j++) {
                // 短块的「多出来的那一列」不存在，跳过
                if (i < dataBlocks[j].length) {
                    result[pos++] = dataBlocks[j][i];
                }
            }
        }
        for (int i = 0; i < eccPerBlock; i++) {
            for (int j = 0; j < blockCount; j++) {
                result[pos++] = eccBlocks[j][i];
            }
        }
        return result;
    }

    /** GF(256) 上的 RS 纠错：在数据后补 eccLen 个纠错码字 */
    private static byte[] reedSolomon(byte[] data, int eccLen) {
        byte[] generator = rsGenerator(eccLen);
        byte[] result = new byte[eccLen];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ result[0];
            System.arraycopy(result, 1, result, 0, eccLen - 1);
            result[eccLen - 1] = 0;
            for (int i = 0; i < eccLen; i++) {
                result[i] ^= (byte) gfMultiply(generator[i] & 0xFF, factor);
            }
        }
        return result;
    }

    /** 生成多项式 ∏(x - α^i)，最高次项系数省略，长度 eccLen */
    private static byte[] rsGenerator(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                result[j] = (byte) gfMultiply(result[j] & 0xFF, root);
                if (j + 1 < degree) {
                    result[j] ^= result[j + 1];
                }
            }
            root = gfMultiply(root, 0x02);
        }
        return result;
    }

    /** GF(2^8) 乘法，本原多项式 0x11D */
    private static int gfMultiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z & 0xFF;
    }

    // ==================== 图形 ====================

    private void drawFunctionPatterns() {
        for (int i = 0; i < size; i++) {
            setFunction(6, i, i % 2 == 0);
            setFunction(i, 6, i % 2 == 0);
        }
        drawFinder(0, 0);
        drawFinder(size - 7, 0);
        drawFinder(0, size - 7);

        int[] align = alignmentPositions();
        int numAlign = align.length;
        for (int i = 0; i < numAlign; i++) {
            for (int j = 0; j < numAlign; j++) {
                // 三个角上的定位图形位置上已经有定位图形，跳过
                if ((i == 0 && j == 0) || (i == 0 && j == numAlign - 1) || (i == numAlign - 1 && j == 0)) {
                    continue;
                }
                drawAlignment(align[i], align[j]);
            }
        }
        // 格式信息与版本信息在数据填充之前就标成「功能模块」：填充与掩码都不得碰它们。
        // 这里画的是占位值，掩码挑选时会用 drawFormatBits(真正的掩码号) 重画
        drawFormatBits(0);
        drawVersion();
        // 格式信息占的是 (8, 0..8) 竖条、(0..8, 8) 横条、(8, size-7..size-1) 与 (size-8..size-1, 8)，
        // 共 31 个模块；drawFormatBits 只覆盖其中 15×2 个，剩下的角上模块（如 (8,8) 与 (8,size-8) 附近）
        // 只有在数据区之外才不破坏图形——这里把整条把位标成功能模块，避免数据/掩码踩到。
        for (int i = 0; i <= 8; i++) {
            markFunction(8, i);
            markFunction(i, 8);
        }
        for (int i = size - 8; i < size; i++) {
            markFunction(8, i);
            markFunction(i, 8);
        }
    }

    /** 只标「功能模块」不改颜色（用于格式信息占位等与 15 位码字不同位置的把位） */
    private void markFunction(int x, int y) {
        isFunction[y][x] = true;
    }

    /** 定位图形：7×7 同心方框，外加一圈浅色隔离带；{@code x/y} 是 7×7 那个方框的左上角（0 / size-7） */
    private void drawFinder(int x, int y) {
        for (int dy = -1; dy <= 7; dy++) {
            for (int dx = -1; dx <= 7; dx++) {
                int xx = x + dx;
                int yy = y + dy;
                if (xx < 0 || xx >= size || yy < 0 || yy >= size) {
                    continue;
                }
                int dist = Math.max(Math.abs(dx - 3), Math.abs(dy - 3));
                setFunction(xx, yy, dist != 2 && dist != 4);
            }
        }
    }

    private void drawAlignment(int x, int y) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                setFunction(x + dx, y + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
            }
        }
    }

    /** 校正图形中心坐标（版本 2 起才有） */
    private int[] alignmentPositions() {
        if (version == 1) {
            return new int[0];
        }
        int numAlign = version / 7 + 2;
        int step = (version * 8 + numAlign * 3 + 5) / (numAlign * 4 - 4) * 2;
        int[] result = new int[numAlign];
        result[0] = 6;
        for (int i = numAlign - 1, pos = size - 7; i >= 1; i--, pos -= step) {
            result[i] = pos;
        }
        return result;
    }

    /**
     * 格式信息（纠错等级 + 掩码号 + BCH 校验），画两遍：左上与「左下 + 右上」。
     *
     * <p>位序照 ISO 18004 图 25：15 位从低位到高位依次落在下面两组坐标上——
     * 左上组（{@code (8,i) i=0..5}、{@code (8,7)}、{@code (8,8)}、{@code (7,8)}、{@code (14-i,8) i=9..14}），
     * 另一组（{@code (size-1-i,8) i=0..7}、{@code (8,size-15+i) i=8..14}）。写错位序的图**看起来很像**二维码，
     * 但扫码器读出的纠错等级与掩码全是别的值，一个码都扫不出来。</p>
     */
    private void drawFormatBits(int mask) {
        int data = ECC_LEVEL_L << 3 | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        }
        int bits = (data << 10 | rem) ^ 0x5412;

        for (int i = 0; i <= 5; i++) {
            setFunction(8, i, getBit(bits, i));
        }
        setFunction(8, 7, getBit(bits, 6));
        setFunction(8, 8, getBit(bits, 7));
        setFunction(7, 8, getBit(bits, 8));
        for (int i = 9; i < 15; i++) {
            setFunction(14 - i, 8, getBit(bits, i));
        }
        for (int i = 0; i < 8; i++) {
            setFunction(size - 1 - i, 8, getBit(bits, i));
        }
        for (int i = 8; i < 15; i++) {
            setFunction(8, size - 15 + i, getBit(bits, i));
        }
        setFunction(8, size - 8, true); // 固定的深色模块
    }

    /** 版本信息（版本 7 起才有） */
    private void drawVersion() {
        if (version < 7) {
            return;
        }
        int rem = version;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
        }
        int bits = version << 12 | rem;
        for (int i = 0; i < 18; i++) {
            boolean bit = getBit(bits, i);
            int a = size - 11 + i % 3;
            int b = i / 3;
            setFunction(a, b, bit);
            setFunction(b, a, bit);
        }
    }

    /** 码字按「两列一折、从右下往左上」的之字形填入（跳过功能图形与竖向定时图形） */
    /**
     * 码字按「两列一折、从右下往左上」的之字形填入（ISO 18004 图 19）：跳过功能图形与竖向定时图形，
     * 每个模块取当前码字的最高位开始逐位填，填满 8 位换下一个码字。
     */
    private void drawCodewords(byte[] data) {
        int bitIndex = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5; // 第 6 列是竖向定时图形，整列跳过
            }
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? size - 1 - vert : vert;
                    if (!isFunction[y][x]) {
                        // 码字填满后剩下的「剩余位」（版本 2–6 是 7 个）按标准必须补 0
                        modules[y][x] = bitIndex < data.length * 8
                                && getBit(data[bitIndex >>> 3] & 0xFF, 7 - (bitIndex & 7));
                        bitIndex++;
                    }
                }
            }
        }
    }

    private void applyBestMask() {
        int bestMask = -1;
        int minPenalty = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            applyMask(mask);
            drawFormatBits(mask);
            int penalty = penaltyScore();
            if (penalty < minPenalty) {
                minPenalty = penalty;
                bestMask = mask;
            }
            applyMask(mask); // 异或两次 = 撤销
        }
        applyMask(bestMask);
        drawFormatBits(bestMask);
    }

    private void applyMask(int mask) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                boolean invert;
                // 掩码公式里的 i/j 对应模块坐标 (x, y)：列 x 与行 y
                switch (mask) {
                    case 0: invert = (x + y) % 2 == 0; break;
                    case 1: invert = y % 2 == 0; break;
                    case 2: invert = x % 3 == 0; break;
                    case 3: invert = (x + y) % 3 == 0; break;
                    case 4: invert = (x / 3 + y / 2) % 2 == 0; break;
                    // 掩码 5/6/7 里 (x*y) 的两项**各自取模**：写成 x*y%2 + x*y%3 时运算符优先级虽然没问题，
                    // 但 0+0==0 与 (0)%2==0 在 x*y=0 的整行整列上会让判定与标准不同，必须显式加括号
                    case 5: invert = (x * y) % 2 + (x * y) % 3 == 0; break;
                    case 6: invert = ((x * y) % 2 + (x * y) % 3) % 2 == 0; break;
                    default: invert = ((x + y) % 2 + x * y % 3) % 2 == 0; break;
                }
                if (invert && !isFunction[y][x]) {
                    modules[y][x] = !modules[y][x];
                }
            }
        }
    }

    /**
     * 罚分（ISO/IEC 18004 的四条规则），用来在 8 种掩码里挑最不容易误读的那个。
     *
     * <p>注意：编码结果并不由罚分唯一确定——扫得出来的二维码才是对的，罚分只影响美观与容错裕度。
     * 单位测试只断言「格式信息、方阵尺寸、功能性图形」这类硬不变量，不断言具体选哪个掩码。</p>
     */
    private int penaltyScore() {
        int result = 0;

        // 规则一：行/列上连续 5 个同色 +3，之后每多 1 个 +1
        for (int y = 0; y < size; y++) {
            result += linePenalty(y, true);
            result += linePenalty(y, false);
        }

        // 规则二：2×2 同色方块 +3
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = modules[y][x];
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) {
                    result += 3;
                }
            }
        }

        // 规则三：形如定位图形的 1:1:3:1:1 序列（前或后接 4 个浅色）+40
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (x + 10 < size && isFinderLike(x, y, 1, 0)) {
                    result += 40;
                }
                if (y + 10 < size && isFinderLike(x, y, 0, 1)) {
                    result += 40;
                }
            }
        }

        // 规则四：深色占比每偏离 50% 满 5% +10
        int dark = 0;
        for (boolean[] row : modules) {
            for (boolean module : row) {
                if (module) {
                    dark++;
                }
            }
        }
        int total = size * size;
        int percent = dark * 100 / total;
        int deviation = Math.abs(percent - 50) / 5;
        return result + deviation * 10;
    }

    /** 一整行（水平）或一整列（垂直）的规则一罚分 */
    private int linePenalty(int index, boolean horizontal) {
        int penalty = 0;
        int run = 1;
        for (int i = 1; i < size; i++) {
            boolean current = horizontal ? modules[index][i] : modules[i][index];
            boolean previous = horizontal ? modules[index][i - 1] : modules[i - 1][index];
            if (current == previous) {
                run++;
            } else {
                if (run >= 5) {
                    penalty += 3 + (run - 5);
                }
                run = 1;
            }
        }
        if (run >= 5) {
            penalty += 3 + (run - 5);
        }
        return penalty;
    }

    /**
     * 从 (x, y) 沿 (dx, dy) 方向是否出现「深浅深 1:1:3:1:1 + 四浅」或「四浅 + 1:1:3:1:1」。
     * 这是 ISO 18004 规则三的两种形态（两种情况之一即可，同一位置只计一次）。
     */
    private boolean isFinderLike(int x, int y, int dx, int dy) {
        int[] core = {1, 0, 1, 1, 1, 0, 1};
        boolean coreMatches = true;
        for (int i = 0; i < 7; i++) {
            if (modules[y + dy * i][x + dx * i] != (core[i] == 1)) {
                coreMatches = false;
                break;
            }
        }
        if (!coreMatches) {
            return false;
        }
        // 前 4 个浅色（起点之前）或后 4 个浅色（终点之后）任一侧成立即算一次
        boolean before = true;
        for (int i = 1; i <= 4; i++) {
            int xx = x - dx * i;
            int yy = y - dy * i;
            if (xx < 0 || yy < 0 || modules[yy][xx]) {
                before = false;
                break;
            }
        }
        boolean after = true;
        for (int i = 7; i <= 10; i++) {
            int xx = x + dx * i;
            int yy = y + dy * i;
            if (xx >= size || yy >= size || modules[yy][xx]) {
                after = false;
                break;
            }
        }
        return before || after;
    }

    /**
     * 画一个功能模块并标记「此处不可被数据/掩码覆盖」。
     *
     * <p>两个方阵都是行优先 {@code [y][x]}——这是本类里最容易写错的一处：一旦某处写成 {@code [x][y]}，
     * 掩码就会在错的位置翻转，图看起来照样像二维码，但没有扫码器读得出来。</p>
     */
    private void setFunction(int x, int y, boolean dark) {
        modules[y][x] = dark;
        isFunction[y][x] = true;
    }

    private static boolean getBit(int value, int index) {
        return ((value >>> index) & 1) != 0;
    }

    // ==================== 位缓冲 ====================

    private static final class BitBuffer {
        private final byte[] bytes;
        private int bitLength;

        BitBuffer(int capacityBits) {
            bytes = new byte[capacityBits / 8 + 1];
            bitLength = 0;
        }

        int length() {
            return bitLength;
        }

        void append(int value, int len) {
            for (int i = len - 1; i >= 0; i--) {
                if (((value >>> i) & 1) != 0) {
                    bytes[bitLength >>> 3] |= (byte) (1 << (7 - (bitLength & 7)));
                }
                bitLength++;
            }
        }

        byte[] toBytes() {
            byte[] result = new byte[(bitLength + 7) / 8];
            System.arraycopy(bytes, 0, result, 0, result.length);
            return result;
        }
    }

}
