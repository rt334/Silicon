/**
 * 音乐播放器 3 档循环模式与旧配置兼容映射测试（独立可编译，不参与模组构建）
 *
 * 用法：javac --release 17 -encoding UTF-8 MusicLoopModeTest.java && java MusicLoopModeTest
 *
 * 镜像 MusicPlayer 中精简后的 3 档循环逻辑：
 * 1. LOOP_LIST(1)=顺序 / LOOP_ONE(2)=单曲循环 / LOOP_SHUFFLE(3)=随机
 * 2. normalizeLoopMode：旧 0(关闭)/1(列表)/4(单停)/越界 → 1(顺序)，旧 2 → 2(单曲循环)，旧 3(乱序)/5(真随机) → 3(随机)，且幂等
 * 3. nextLoopMode / cycleLoopMode：顺序(1) → 随机(3) → 单曲循环(2) → 顺序(1)
 * 4. autoAdvance / advanceSafely：顺序回绕、单曲循环重播、随机队列遍历不重播
 */
public class MusicLoopModeTest {
    static final int LOOP_LIST = 1, LOOP_ONE = 2, LOOP_SHUFFLE = 3;
    static int total = 0, pass = 0;

    static int normalizeLoopMode(int raw) {
        switch (raw) {
            case LOOP_ONE:
                return LOOP_ONE;
            case LOOP_SHUFFLE:
            case 5:
                return LOOP_SHUFFLE;
            default:
                return LOOP_LIST;
        }
    }

    static int nextLoopMode(int mode) {
        switch (normalizeLoopMode(mode)) {
            case LOOP_LIST:
                return LOOP_SHUFFLE;
            case LOOP_SHUFFLE:
                return LOOP_ONE;
            default:
                return LOOP_LIST;
        }
    }

    static int nextIndex(int mode, int current, int[] scope, int[] shuffleOrder, int delta) {
        int size = scope.length;
        if (size == 0) return -1;
        if (mode == LOOP_SHUFFLE) {
            int cur = -1;
            for (int i = 0; i < shuffleOrder.length; i++) {
                if (shuffleOrder[i] == current) { cur = i; break; }
            }
            int nxt = cur < 0 ? (delta > 0 ? 0 : shuffleOrder.length - 1)
                    : ((cur + delta) % shuffleOrder.length + shuffleOrder.length) % shuffleOrder.length;
            return shuffleOrder[nxt];
        } else {
            int pos = -1;
            for (int i = 0; i < size; i++) {
                if (scope[i] == current) { pos = i; break; }
            }
            int nxt = pos < 0 ? (delta > 0 ? 0 : size - 1) : ((pos + delta) % size + size) % size;
            return scope[nxt];
        }
    }

    static void check(boolean cond, String msg) {
        total++;
        if (cond) {
            pass++;
            System.out.println("PASS " + msg);
        } else {
            System.out.println("FAIL " + msg);
        }
    }

    public static void main(String[] args) {
        // 1. 旧 6 档配置值平滑兼容映射
        check(normalizeLoopMode(0) == LOOP_LIST, "旧 0(关闭) -> 1(顺序)");
        check(normalizeLoopMode(1) == LOOP_LIST, "旧 1(列表) -> 1(顺序)");
        check(normalizeLoopMode(2) == LOOP_ONE, "旧 2(单曲) -> 2(单曲循环)");
        check(normalizeLoopMode(3) == LOOP_SHUFFLE, "旧 3(乱序) -> 3(随机)");
        check(normalizeLoopMode(4) == LOOP_LIST, "旧 4(单停) -> 1(顺序)");
        check(normalizeLoopMode(5) == LOOP_SHUFFLE, "旧 5(真随机) -> 3(随机)");

        // 2. 越界脏值兜底与幂等性
        check(normalizeLoopMode(-1) == LOOP_LIST, "脏值 -1 -> 1(顺序)");
        check(normalizeLoopMode(6) == LOOP_LIST, "脏值 6 -> 1(顺序)");
        check(normalizeLoopMode(99) == LOOP_LIST, "脏值 99 -> 1(顺序)");
        for (int v = -2; v <= 8; v++) {
            int once = normalizeLoopMode(v);
            check(normalizeLoopMode(once) == once, "幂等性: raw=" + v + " -> " + once);
        }

        // 3. 3 档切换顺序：顺序(1) -> 随机(3) -> 单曲循环(2) -> 顺序(1)
        int m = LOOP_LIST;
        m = nextLoopMode(m); check(m == LOOP_SHUFFLE, "切换1: 顺序 -> 随机");
        m = nextLoopMode(m); check(m == LOOP_ONE, "切换2: 随机 -> 单曲循环");
        m = nextLoopMode(m); check(m == LOOP_LIST, "切换3: 单曲循环 -> 顺序");
        check(nextLoopMode(0) == LOOP_SHUFFLE, "旧值 0 经归一后下一步为随机");
        check(nextLoopMode(5) == LOOP_ONE, "旧值 5 经归一后下一步为单曲循环");

        // 4. 顺序与随机切歌（含作用域外起播、回绕与上一首）
        int[] scope = {2, 5, 8};
        int[] shuffle = {8, 2, 5};
        check(nextIndex(LOOP_LIST, 2, scope, shuffle, 1) == 5, "顺序下一首: 2 -> 5");
        check(nextIndex(LOOP_LIST, 8, scope, shuffle, 1) == 2, "顺序末尾回绕: 8 -> 2");
        check(nextIndex(LOOP_LIST, 2, scope, shuffle, -1) == 8, "顺序首曲上一首回绕: 2 -> 8");
        check(nextIndex(LOOP_LIST, 99, scope, shuffle, 1) == 2, "顺序越域下一首落首曲: 99 -> 2");
        check(nextIndex(LOOP_SHUFFLE, 8, scope, shuffle, 1) == 2, "随机下一首按队列推进: 8 -> 2");
        check(nextIndex(LOOP_SHUFFLE, 5, scope, shuffle, 1) == 8, "随机末尾回绕: 5 -> 8");
        check(nextIndex(LOOP_SHUFFLE, 8, scope, shuffle, -1) == 5, "随机上一首回退: 8 -> 5");
        check(nextIndex(LOOP_ONE, 2, scope, shuffle, 1) == 5, "单曲循环手动下一首顺序切歌: 2 -> 5");

        System.out.println("== 结果: " + pass + "/" + total + " 通过 ==");
        if (pass != total) System.exit(1);
    }
}
