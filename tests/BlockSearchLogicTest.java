import silicon.ui.BlockSearchLogic;
import silicon.ui.BlockSearchLogic.PinyinEntry;

import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 方块搜索纯逻辑单元测试（无头独立可运行，零 Arc / Mindustry 运行时依赖）。
 *
 * 用法：
 *   javac --release 17 -d /tmp/bs_test src/silicon/ui/BlockSearchLogic.java tests/BlockSearchLogicTest.java
 *   java -cp /tmp/bs_test BlockSearchLogicTest
 */
public class BlockSearchLogicTest {
    private static int pass = 0;
    private static int total = 0;

    private static void check(String name, boolean cond, String detail) {
        total++;
        if (cond) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            System.out.println("  [FAIL] " + name + (detail.isEmpty() ? "" : " :: " + detail));
        }
    }

    private static int score(String internalName, String localizedName, String[] table, String rawQuery) {
        String q = BlockSearchLogic.normalizeQuery(rawQuery);
        String[] tokens = BlockSearchLogic.splitTokens(q);
        PinyinEntry py = BlockSearchLogic.buildPinyin(localizedName, table);
        return BlockSearchLogic.scoreBlock(internalName, localizedName, py, q, tokens);
    }

    public static void main(String[] args) throws Exception {
        String[] table;
        try (InputStream in = new FileInputStream("pinyin.txt")) {
            table = BlockSearchLogic.parsePinyinTable(in);
        }

        // 1. 查询归一化与分词
        check("归一化去除首尾空格并合并连续空白且转小写",
                "satellite   console".equals(BlockSearchLogic.normalizeQuery("  Satellite   Console  ")) == false
                        && "satellite console".equals(BlockSearchLogic.normalizeQuery("  Satellite\t  Console  ")),
                "actual=" + BlockSearchLogic.normalizeQuery("  Satellite\t  Console  "));
        String[] toks = BlockSearchLogic.splitTokens(BlockSearchLogic.normalizeQuery("  卫星   发射 "));
        check("空格多词拆分得到 2 个非空词",
                toks.length == 2 && "卫星".equals(toks[0]) && "发射".equals(toks[1]),
                "len=" + toks.length);

        // 2. 相关度分档排序（精确 > 前缀 > 包含 > 拼音首字母 > 音节边界 > 模糊）
        int sExact = score("silicon-smelter", "硅", table, "硅");
        int sPrefix = score("silicon-smelter", "硅冶炼厂", table, "硅");
        int sContains = score("graphite-silicon", "石墨硅厂", table, "硅");
        check("本地化名分档严格递减：精确 > 前缀 > 包含",
                sExact > sPrefix && sPrefix > sContains && sContains > 0,
                "exact=" + sExact + " prefix=" + sPrefix + " contains=" + sContains);

        int sInitExact = score("silicon-satellite-console", "卫星控制台", table, "wxkzt");
        int sInitPrefix = score("silicon-satellite-console", "卫星控制台", table, "wx");
        int sSylPrefix = score("silicon-satellite-console", "卫星控制台", table, "weix");
        int sInitContains = score("silicon-satellite-console", "卫星控制台", table, "kzt");
        int sInitSubseq = score("silicon-satellite-console", "卫星控制台", table, "wxt");
        check("拼音分档严格递减：首字母精确 > 首字母前缀 > 音节前缀 > 首字母包含 > 首字母子序列",
                sInitExact > sInitPrefix
                        && sInitPrefix > sSylPrefix
                        && sSylPrefix > sInitContains
                        && sInitContains > sInitSubseq
                        && sInitSubseq > 0,
                "initExact=" + sInitExact + " initPrefix=" + sInitPrefix + " sylPrefix=" + sSylPrefix
                        + " initContains=" + sInitContains + " initSubseq=" + sInitSubseq);

        // 3. 消除全拼跨音节子序列噪音
        int sNoiseSi = score("sand-stone", "沙石", table, "si");
        check("消除噪音：'si' 不再误命中 '沙石' (sha shi)",
                sNoiseSi == 0,
                "score=" + sNoiseSi);
        int sSingleVowel = score("sand-stone", "沙石", table, "a");
        check("消除单字母元音噪音：'a' 不命中 '沙石'",
                sSingleVowel == 0,
                "score=" + sSingleVowel);
        int sSingleInitial = score("sand-stone", "沙石", table, "s");
        check("单字母首字母依然正常命中：'s' 命中 '沙石'",
                sSingleInitial > 0,
                "score=" + sSingleInitial);

        // 4. 高频多音字兼容
        int sChongGouInit = score("additive-reconstructor", "重构工厂", table, "cg");
        int sChongGouFull = score("additive-reconstructor", "重构工厂", table, "chonggou");
        int sZhongGouFull = score("additive-reconstructor", "重构工厂", table, "zhonggou");
        check("多音字 '重' 同时支持 chong 与 zhong（重构工厂）",
                sChongGouInit > 0 && sChongGouFull > 0 && sZhongGouFull > 0,
                "cg=" + sChongGouInit + " chonggou=" + sChongGouFull + " zhonggou=" + sZhongGouFull);

        int sChang = score("long-range", "长程炮塔", table, "changcheng");
        int sTiao = score("regulator", "调节器", table, "tiao");
        int sJiaoZhun = score("calibrator", "校准器", table, "jiaozhun");
        int sBuJi = score("supply-depot", "补给站", table, "buji");
        check("多音字 长/调/校/给 常见读音均可命中",
                sChang > 0 && sTiao > 0 && sJiaoZhun > 0 && sBuJi > 0,
                "chang=" + sChang + " tiao=" + sTiao + " jiaozhun=" + sJiaoZhun + " buji=" + sBuJi);

        // 5. 多关键词空格分词（AND 语义 + 整串精确加权）
        int sAndHit = score("silicon-satellite-launcher", "卫星发射中枢", table, "卫星 发射");
        int sAndPinyinMix = score("silicon-satellite-launcher", "卫星发射中枢", table, "wx 中枢");
        int sAndMiss = score("silicon-satellite-launcher", "卫星发射中枢", table, "卫星 墙");
        check("多词 AND 命中（中文+中文 / 拼音+中文），缺任一词返回 0",
                sAndHit > 0 && sAndPinyinMix > 0 && sAndMiss == 0,
                "hit=" + sAndHit + " mix=" + sAndPinyinMix + " miss=" + sAndMiss);

        int sExactPhrase = score("copper-wall", "Copper Wall", table, "copper wall");
        int sLongerPhrase = score("copper-wall-large", "Copper Wall Large", table, "copper wall");
        check("英文多词整串精确命中排在更长名称之前",
                sExactPhrase > sLongerPhrase && sLongerPhrase > 0,
                "exact=" + sExactPhrase + " longer=" + sLongerPhrase);

        // 6. 内部名连字符分段前缀加权
        int sSegPrefix = score("silicon-satellite-console", "控制台", table, "satellite");
        int sPlainContains = score("silicon-mysatellite-x", "控制台", table, "satellite");
        check("内部名连字符分段前缀得分高于普通子串包含",
                sSegPrefix > sPlainContains && sPlainContains > 0,
                "seg=" + sSegPrefix + " plain=" + sPlainContains);

        // 7. 负缓存：无中文字符返回共享 EMPTY 单例
        PinyinEntry enEntry = BlockSearchLogic.buildPinyin("Copper Wall", table);
        check("纯英文展示名返回共享 PinyinEntry.EMPTY",
                enEntry == PinyinEntry.EMPTY && enEntry.isEmpty(),
                "");

        // 8. 历史记录纯逻辑（上限 8、去重置顶、单条删除）
        List<String> hist = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            BlockSearchLogic.addHistoryEntry(hist, "q" + i, BlockSearchLogic.DEFAULT_MAX_HISTORY);
        }
        check("历史记录裁剪至上限 8 且最新项置顶",
                hist.size() == 8 && "q10".equals(hist.get(0)) && "q3".equals(hist.get(7)),
                "hist=" + hist);

        BlockSearchLogic.addHistoryEntry(hist, "q5", BlockSearchLogic.DEFAULT_MAX_HISTORY);
        check("重复搜索去重并置顶，总数不变",
                hist.size() == 8 && "q5".equals(hist.get(0)) && "q10".equals(hist.get(1)),
                "hist=" + hist);

        boolean removed = BlockSearchLogic.removeHistoryEntry(hist, "q7");
        check("单条删除历史记录生效",
                removed && hist.size() == 7 && !hist.contains("q7"),
                "hist=" + hist);

        System.out.println("BlockSearchLogicTest: " + pass + "/" + total + " passed.");
        if (pass != total) {
            System.exit(1);
        }
    }
}
