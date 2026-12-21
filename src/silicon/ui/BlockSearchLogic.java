package silicon.ui;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 方块搜索纯逻辑模块（零 Arc / Mindustry 运行时依赖，支持独立无头单元测试）。
 *
 * <p>职责：
 * <ul>
 *   <li>查询归一化与空格多关键词分词（AND 语义）</li>
 *   <li>中文拼音解析与高频多音字多读音扩展</li>
 *   <li>按匹配质量分层打分（名称精确/前缀/包含 > 拼音首字母 > 音节边界全拼 > 首字母/音节前缀模糊），
 *       消除全拼跨音节子序列误匹配噪音</li>
 *   <li>搜索历史去重、置顶、单条删除与上限裁剪</li>
 * </ul>
 */
public final class BlockSearchLogic {
    public static final int DEFAULT_MAX_HISTORY = 8;

    // 匹配质量分档（越高越靠前，0 表示不匹配）
    public static final int SCORE_NONE = 0;
    public static final int SCORE_EXACT_LOCALIZED = 1000;
    public static final int SCORE_EXACT_NAME = 980;
    public static final int SCORE_PREFIX_LOCALIZED = 900;
    public static final int SCORE_PREFIX_NAME = 850;
    public static final int SCORE_SEGMENT_PREFIX_NAME = 830;
    public static final int SCORE_CONTAINS_LOCALIZED = 800;
    public static final int SCORE_CONTAINS_NAME = 700;
    public static final int SCORE_PINYIN_INITIALS_EXACT = 680;
    public static final int SCORE_PINYIN_INITIALS_PREFIX = 640;
    public static final int SCORE_PINYIN_FULL_EXACT = 620;
    public static final int SCORE_PINYIN_SYLLABLE_PREFIX = 580;
    public static final int SCORE_PINYIN_INITIALS_CONTAINS = 540;
    public static final int SCORE_PINYIN_SYLLABLE_SUBSTRING = 500;
    public static final int SCORE_PINYIN_FULL_CONTAINS = 440;
    public static final int SCORE_PINYIN_SYLLABLE_CHAIN = 360;
    public static final int SCORE_PINYIN_INITIALS_SUBSEQ = 320;

    /**
     * 高频多音字补充读音表（无声调、ü→v）。
     * {@code /pinyin.txt} 每字仅保留首读音；这里补充游戏方块与模组词条中常见的其他读音。
     */
    private static final Map<Character, String[]> POLYPHONES = buildPolyphones();

    private static Map<Character, String[]> buildPolyphones() {
        Map<Character, String[]> m = new HashMap<>();
        // 工业 / 军事 / 模组高频多音字
        putPoly(m, '重', "zhong", "chong");   // 重型 / 重构工厂 / 重置
        putPoly(m, '长', "chang", "zhang");   // 长程 / 生长
        putPoly(m, '传', "chuan", "zhuan");   // 传送带 / 传输中枢
        putPoly(m, '弹', "dan", "tan");       // 弹药 / 导弹 / 弹性
        putPoly(m, '调', "tiao", "diao");     // 调节器 / 调度
        putPoly(m, '行', "xing", "hang");     // 行星 / 运行 / 航行
        putPoly(m, '率', "lv", "shuai");      // 效率 / 功率 / 速率
        putPoly(m, '校', "jiao", "xiao");     // 校准
        putPoly(m, '削', "xue", "xiao");      // 削弱
        putPoly(m, '给', "gei", "ji");        // 补给 / 供给
        putPoly(m, '系', "xi", "ji");         // 系统
        putPoly(m, '塞', "sai", "se");        // 阻塞 / 活塞
        putPoly(m, '降', "jiang", "xiang");   // 降落 / 降级
        putPoly(m, '壳', "ke", "qiao");       // 外壳
        putPoly(m, '藏', "cang", "zang");     // 储藏
        putPoly(m, '脉', "mai", "mo");        // 脉冲
        putPoly(m, '模', "mo", "mu");         // 模块 / 模板 / 模式
        putPoly(m, '数', "shu", "shuo");      // 数字 / 计数
        putPoly(m, '参', "can", "shen");      // 参数
        putPoly(m, '差', "cha", "chai", "ci");// 差分 / 误差
        putPoly(m, '强', "qiang", "jiang");   // 强化 / 强度
        putPoly(m, '单', "dan", "shan");      // 单元 / 单位
        putPoly(m, '角', "jiao", "jue");      // 广角 / 角度
        putPoly(m, '屏', "ping", "bing");     // 屏蔽 / 屏幕
        putPoly(m, '折', "zhe", "she");       // 折射
        putPoly(m, '地', "di", "de");         // 地面 / 基地
        putPoly(m, '炮', "pao", "bao");       // 炮塔 / 离子炮
        putPoly(m, '石', "shi", "dan");       // 石油 / 石墨
        putPoly(m, '度', "du", "duo");        // 强度 / 温度
        putPoly(m, '落', "luo", "lao");       // 降落
        putPoly(m, '区', "qu", "ou");         // 区域 / 区块
        putPoly(m, '核', "he", "hu");         // 核心 / 核电
        putPoly(m, '绿', "lv", "lu");         // 绿
        putPoly(m, '卡', "ka", "qia");        // 卡片
        putPoly(m, '圈', "quan", "juan");     // 线圈
        putPoly(m, '露', "lu", "lou");        // 暴露
        putPoly(m, '省', "sheng", "xing");    // 节省
        putPoly(m, '盛', "sheng", "cheng");   // 盛放
        putPoly(m, '秘', "mi", "bi");         // 秘
        putPoly(m, '刹', "sha", "cha");       // 刹车
        putPoly(m, '薄', "bao", "bo");        // 薄
        putPoly(m, '暴', "bao", "pu");        // 暴
        putPoly(m, '和', "he", "huo");        // 和
        putPoly(m, '得', "de", "dei");        // 得
        putPoly(m, '着', "zhe", "zhuo", "zhao");
        putPoly(m, '乐', "le", "yue");        // 音乐
        return m;
    }

    private static void putPoly(Map<Character, String[]> map, char ch, String... readings) {
        map.put(ch, readings);
    }

    private BlockSearchLogic() {
    }

    /** 单个方块的拼音缓存条目；无中文字符时复用 {@link #EMPTY} 实现负缓存。 */
    public static final class PinyinEntry {
        public static final PinyinEntry EMPTY = new PinyinEntry(new String[0][], "");

        /** 第 i 个汉字对应的全部合法读音（通常 1 个，多音字 2~3 个）。 */
        public final String[][] syllables;
        /** 首读音拼接全拼，用于保底子串检索。 */
        public final String primaryFull;

        PinyinEntry(String[][] syllables, String primaryFull) {
            this.syllables = syllables;
            this.primaryFull = primaryFull;
        }

        public boolean isEmpty() {
            return syllables.length == 0;
        }
    }

    /** 解析 /pinyin.txt 流为 BMP 索引表（长度 0x10000）。 */
    public static String[] parsePinyinTable(InputStream in) throws IOException {
        String[] table = new String[0x10000];
        if (in == null) return table;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                int sp = line.indexOf(' ');
                if (sp <= 0) continue;
                try {
                    int cp = Integer.parseInt(line.substring(0, sp), 16);
                    if (cp >= 0 && cp < table.length) {
                        String py = line.substring(sp + 1).trim().toLowerCase(Locale.ROOT);
                        if (!py.isEmpty()) table[cp] = py;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return table;
    }

    /** 为展示名构建拼音条目（含多音字扩展）；不含汉字时返回 {@link PinyinEntry#EMPTY}。 */
    public static PinyinEntry buildPinyin(String localizedName, String[] pinyinTable) {
        if (localizedName == null || localizedName.isEmpty() || pinyinTable == null) {
            return PinyinEntry.EMPTY;
        }
        List<String[]> list = null;
        StringBuilder primaryFull = null;

        for (int i = 0; i < localizedName.length(); i++) {
            char c = localizedName.charAt(i);
            String base = c < pinyinTable.length ? pinyinTable[c] : null;
            String[] poly = POLYPHONES.get(c);
            if (base == null && poly == null) continue;

            String[] readings = mergeReadings(base, poly);
            if (readings.length == 0) continue;

            if (list == null) {
                list = new ArrayList<>(localizedName.length());
                primaryFull = new StringBuilder(localizedName.length() * 4);
            }
            list.add(readings);
            primaryFull.append(readings[0]);
        }

        if (list == null || list.isEmpty()) {
            return PinyinEntry.EMPTY;
        }
        return new PinyinEntry(list.toArray(new String[0][]), primaryFull.toString());
    }

    private static String[] mergeReadings(String base, String[] poly) {
        if (poly == null) {
            return (base == null || base.isEmpty()) ? new String[0] : new String[]{base};
        }
        if (base == null || base.isEmpty()) {
            return poly;
        }
        for (String p : poly) {
            if (base.equals(p)) return poly;
        }
        String[] merged = new String[poly.length + 1];
        merged[0] = base;
        System.arraycopy(poly, 0, merged, 1, poly.length);
        return merged;
    }

    /** 查询归一化：首尾去空格、连续空白压成单空格、转小写。 */
    public static String normalizeQuery(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(trimmed.length());
        boolean prevSpace = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c)) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(Character.toLowerCase(c));
                prevSpace = false;
            }
        }
        return sb.toString();
    }

    /** 按空格拆分为非空关键词数组（输入应已归一化）。 */
    public static String[] splitTokens(String normalizedQuery) {
        if (normalizedQuery == null || normalizedQuery.isEmpty()) return new String[0];
        String[] raw = normalizedQuery.split(" ");
        int count = 0;
        for (String s : raw) {
            if (!s.isEmpty()) count++;
        }
        if (count == raw.length) return raw;
        String[] out = new String[count];
        int idx = 0;
        for (String s : raw) {
            if (!s.isEmpty()) out[idx++] = s;
        }
        return out;
    }

    /**
     * 计算方块对归一化查询的综合相关度分值（0 表示不匹配，分值越高排越前）。
     *
     * <p>多词查询（如 {@code "卫星 发射"}）采用 AND 语义：每个词都必须命中，
     * 综合分由最弱词档位主导并叠加平均分，保证双词高命中稳压单高一低。
     */
    public static int scoreBlock(String internalName, String localizedName, PinyinEntry pinyin,
                                 String normalizedQuery, String[] tokens) {
        if (normalizedQuery == null || normalizedQuery.isEmpty() || tokens == null || tokens.length == 0) {
            return SCORE_NONE;
        }
        String nameLower = internalName == null ? "" : internalName.toLowerCase(Locale.ROOT);
        String locLower = localizedName == null ? "" : localizedName.toLowerCase(Locale.ROOT);

        if (tokens.length == 1) {
            int s = scoreToken(nameLower, locLower, pinyin, tokens[0]);
            return s == SCORE_NONE ? SCORE_NONE : s * 101;
        }

        // 多词查询：如果整串（含空格，如 "copper wall"）直接精确/前缀命中，给最高优先级
        int fullPhraseScore = 0;
        if (locLower.equals(normalizedQuery)) {
            fullPhraseScore = SCORE_EXACT_LOCALIZED;
        } else if (nameLower.equals(normalizedQuery)) {
            fullPhraseScore = SCORE_EXACT_NAME;
        } else if (locLower.startsWith(normalizedQuery)) {
            fullPhraseScore = SCORE_PREFIX_LOCALIZED;
        }

        int minScore = Integer.MAX_VALUE;
        int sumScore = 0;
        for (String token : tokens) {
            int s = scoreToken(nameLower, locLower, pinyin, token);
            if (s == SCORE_NONE) return SCORE_NONE;
            if (s < minScore) minScore = s;
            sumScore += s;
        }
        int combined = minScore * 100 + (sumScore / tokens.length);
        int phraseCombined = fullPhraseScore * 101;
        return Math.max(combined, phraseCombined);
    }

    /** 计算单个关键词对单个方块的匹配分值（0 表示不匹配）。 */
    public static int scoreToken(String nameLower, String locLower, PinyinEntry pinyin, String q) {
        if (q == null || q.isEmpty()) return SCORE_NONE;

        // 1. 直接文本匹配（本地化展示名与内部名）
        if (locLower.equals(q)) return SCORE_EXACT_LOCALIZED;
        if (nameLower.equals(q)) return SCORE_EXACT_NAME;
        if (locLower.startsWith(q)) return SCORE_PREFIX_LOCALIZED;
        if (nameLower.startsWith(q)) return SCORE_PREFIX_NAME;
        if (isHyphenSegmentPrefix(nameLower, q)) return SCORE_SEGMENT_PREFIX_NAME;
        if (locLower.contains(q)) return SCORE_CONTAINS_LOCALIZED;

        int best = nameLower.contains(q) ? SCORE_CONTAINS_NAME : SCORE_NONE;

        // 2. 拼音匹配（仅当方块存在中文且查询为 ASCII 字母时执行，避免无谓遍历）
        if (pinyin != null && !pinyin.isEmpty() && isAsciiLetters(q)) {
            int pyScore = scorePinyin(pinyin, q);
            if (pyScore > best) best = pyScore;
        }
        return best;
    }

    /** 判断 q 是否命中内部名某个连字符分段前缀（如 silicon-satellite-console 命中 satellite / console）。 */
    static boolean isHyphenSegmentPrefix(String nameLower, String q) {
        int idx = 0;
        while ((idx = nameLower.indexOf('-', idx)) >= 0) {
            int start = idx + 1;
            if (nameLower.startsWith(q, start)) return true;
            idx = start;
        }
        return false;
    }

    static boolean isAsciiLetters(String q) {
        for (int i = 0; i < q.length(); i++) {
            char c = q.charAt(i);
            if (c < 'a' || c > 'z') return false;
        }
        return true;
    }

    /** 拼音分层打分（支持多音字，禁止跨音节全拼散乱子序列误命中）。 */
    static int scorePinyin(PinyinEntry py, String q) {
        String[][] syls = py.syllables;
        int n = syls.length;
        int qLen = q.length();

        // 2.1 首字母精确 / 前缀
        if (qLen <= n && matchInitialsAt(syls, 0, q)) {
            return qLen == n ? SCORE_PINYIN_INITIALS_EXACT : SCORE_PINYIN_INITIALS_PREFIX;
        }

        // 2.2 从首字开始的音节边界匹配（全拼精确 / 音节边界前缀，如 chonggou / chongg / cgou）
        int headMatch = matchSyllableContiguous(syls, 0, q);
        if (headMatch == 2) return SCORE_PINYIN_FULL_EXACT;
        if (headMatch == 1) return SCORE_PINYIN_SYLLABLE_PREFIX;

        // 2.3 首字母连续子串（如 kzt 命中 卫星控制台）
        if (qLen < n) {
            for (int start = 1; start <= n - qLen; start++) {
                if (matchInitialsAt(syls, start, q)) {
                    return SCORE_PINYIN_INITIALS_CONTAINS;
                }
            }
        }

        // 2.4 从中间字开始的音节边界连续匹配（如 kongzhi / gou 命中 卫星控制台 / 重构工厂）
        for (int start = 1; start < n; start++) {
            if (matchSyllableContiguous(syls, start, q) > 0) {
                return SCORE_PINYIN_SYLLABLE_SUBSTRING;
            }
        }

        // 2.5 首读音完整全拼连续子串（至少 2 字母，避免单字母元音命中过半汉字；不做散乱子序列）
        if (qLen >= 2 && py.primaryFull.contains(q)) {
            return SCORE_PINYIN_FULL_CONTAINS;
        }

        // 2.6 模糊跳字匹配（仅限长度 >= 2，且必须落在音节开头或首字母上，严格杜绝 "si" 命中 "sha shi"）
        if (qLen >= 2) {
            if (matchSyllableChainWithSkip(syls, q)) {
                return SCORE_PINYIN_SYLLABLE_CHAIN;
            }
            if (matchInitialsSubsequence(syls, q)) {
                return SCORE_PINYIN_INITIALS_SUBSEQ;
            }
        }

        return SCORE_NONE;
    }

    private static boolean matchInitialsAt(String[][] syls, int start, String q) {
        for (int i = 0; i < q.length(); i++) {
            if (!matchesAnyInitial(syls[start + i], q.charAt(i))) return false;
        }
        return true;
    }

    private static boolean matchesAnyInitial(String[] readings, char ch) {
        for (String r : readings) {
            if (!r.isEmpty() && r.charAt(0) == ch) return true;
        }
        return false;
    }

    private static boolean matchInitialsSubsequence(String[][] syls, String q) {
        int qi = 0;
        for (int i = 0; i < syls.length && qi < q.length(); i++) {
            if (matchesAnyInitial(syls[i], q.charAt(qi))) {
                qi++;
            }
        }
        return qi == q.length();
    }

    /**
     * 从 {@code startIdx} 开始连续匹配音节（不可跳字）。
     * 返回：2 = 恰好消费到末尾汉字且最后音节完整匹配（全拼精确）；1 = 消费完 q（前缀或首字母混拼）；0 = 不匹配。
     */
    private static int matchSyllableContiguous(String[][] syls, int startIdx, String q) {
        int n = syls.length;
        int qLen = q.length();
        // state[idx][pos]: 0 = unvisited, 1 = visited (dead)
        boolean[][] dead = new boolean[n + 1][qLen + 1];
        return dfsContiguous(syls, startIdx, 0, q, dead);
    }

    private static int dfsContiguous(String[][] syls, int idx, int pos, String q, boolean[][] dead) {
        int qLen = q.length();
        if (pos == qLen) {
            return idx == syls.length ? 2 : 1;
        }
        if (idx >= syls.length || dead[idx][pos]) return 0;

        int best = 0;
        int rem = qLen - pos;
        for (String r : syls[idx]) {
            int rLen = r.length();
            if (rLen == 0) continue;

            // 完整消费该音节
            if (rem >= rLen && q.regionMatches(pos, r, 0, rLen)) {
                int res = dfsContiguous(syls, idx + 1, pos + rLen, q, dead);
                if (res == 2) return 2;
                if (res > best) best = res;
            }
            // 作为末段前缀（消费剩余全部查询字符）
            if (rem < rLen && r.regionMatches(0, q, pos, rem)) {
                if (1 > best) best = 1;
            }
            // 仅消费首字母并进入下一字（支持如 cgou / wxing 的首字母+全拼混输）
            if (rLen > 1 && q.charAt(pos) == r.charAt(0) && rem > 1) {
                int res = dfsContiguous(syls, idx + 1, pos + 1, q, dead);
                if (res > 0 && 1 > best) best = 1;
            }
        }
        if (best == 0) dead[idx][pos] = true;
        return best;
    }

    /**
     * 允许跳过中间汉字的音节前缀链匹配（每个消费段必须从某汉字的音节开头匹配，
     * 可匹配首字母、部分前缀或完整音节，但不可从音节中间截断）。
     */
    private static boolean matchSyllableChainWithSkip(String[][] syls, String q) {
        int n = syls.length;
        int qLen = q.length();
        boolean[][] dead = new boolean[n + 1][qLen + 1];
        return dfsChain(syls, 0, 0, q, dead);
    }

    private static boolean dfsChain(String[][] syls, int idx, int pos, String q, boolean[][] dead) {
        int qLen = q.length();
        if (pos == qLen) return true;
        if (idx >= syls.length || dead[idx][pos]) return false;

        int rem = qLen - pos;
        for (String r : syls[idx]) {
            int rLen = r.length();
            if (rLen == 0) continue;

            // 匹配完整音节
            if (rem >= rLen && q.regionMatches(pos, r, 0, rLen)) {
                if (dfsChain(syls, idx + 1, pos + rLen, q, dead)) return true;
            }
            // 匹配当前查询剩余全部作为该音节前缀
            if (rem < rLen && r.regionMatches(0, q, pos, rem)) {
                return true;
            }
            // 匹配首字母后跳到后续字
            if (rLen > 1 && q.charAt(pos) == r.charAt(0)) {
                if (dfsChain(syls, idx + 1, pos + 1, q, dead)) return true;
            }
        }

        // 跳过当前字
        if (dfsChain(syls, idx + 1, pos, q, dead)) return true;

        dead[idx][pos] = true;
        return false;
    }

    // ---- 搜索历史纯逻辑 ----

    /** 向历史记录列表插入一条查询（去重、置顶、裁剪至 maxSize）。 */
    public static boolean addHistoryEntry(List<String> history, String query, int maxSize) {
        if (history == null || query == null || maxSize <= 0) return false;
        String trimmed = query.trim();
        if (trimmed.isEmpty()) return false;
        history.remove(trimmed);
        history.add(0, trimmed);
        while (history.size() > maxSize) {
            history.remove(history.size() - 1);
        }
        return true;
    }

    /** 从历史记录列表删除指定条目。 */
    public static boolean removeHistoryEntry(List<String> history, String query) {
        if (history == null || query == null) return false;
        return history.remove(query);
    }
}
