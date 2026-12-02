package io.qvx7n.meter;

/**
 * 充值提醒的判定规则 —— 刻意做成不依赖 Android / org.json 的纯函数，
 * 这样本机 JDK 就能直接跑测试，不用等 CI、也不用靠眼睛推。
 *
 * 约定：
 *   levels    提醒档位数组，顺序随意（内部自己找最大/最小）
 *   value     当前值（电=剩余电量，水=剩余金额）
 *   last      上次已经提醒过的档位；NaN 表示没提醒过
 */
final class AlertRule {

    private AlertRule() {
    }

    /** 所有档位里最高的那一档；没有档位返回 NaN */
    static double top(double[] levels) {
        if (levels == null || levels.length == 0) {
            return Double.NaN;
        }
        double t = levels[0];
        for (int i = 1; i < levels.length; i++) {
            if (levels[i] > t) {
                t = levels[i];
            }
        }
        return t;
    }

    /**
     * 当前值「已跌破的最深一档」：满足 value <= 档位 的所有档位里最小的那个。
     * 一个都没跌破返回 NaN。
     *
     * 关键点：一次从 12 掉到 0.5，会直接返回 1（而不是依次返回 10/5/3/1），
     * 所以只会提醒一条「已到 1 度」，不会连炸四条。
     */
    static double crossed(double[] levels, double value) {
        if (levels == null || levels.length == 0) {
            return Double.NaN;
        }
        double best = Double.NaN;
        for (int i = 0; i < levels.length; i++) {
            double t = levels[i];
            if (value <= t && (Double.isNaN(best) || t < best)) {
                best = t;
            }
        }
        return best;
    }

    /** 是否该发提醒：第一次跌破，或跌得比上次更深 */
    static boolean shouldAlert(double crossed, double last) {
        if (Double.isNaN(crossed)) {
            return false;
        }
        return Double.isNaN(last) || crossed < last;
    }

    /** 数值是否已经回到最高档之上（充值/换表）—— 回到上面就要清空记录，允许下次重新逐档提醒 */
    static boolean recovered(double[] levels, double value) {
        double t = top(levels);
        if (Double.isNaN(t)) {
            return false;
        }
        return value > t;
    }
}