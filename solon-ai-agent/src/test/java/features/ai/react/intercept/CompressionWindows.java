package features.ai.react.intercept;

import org.noear.solon.ai.agent.react.intercept.ContextCompressionInterceptor;
import org.noear.solon.ai.chat.ChatModel;
import org.noear.solon.ai.chat.message.ChatMessage;

import java.lang.reflect.Method;
import java.util.List;

/**
 * 测试辅助：压缩只按 Token 估算触发（不再按消息条数），测试用小窗口让当前消息刚好超过阈值。
 *
 * <p>触发条件为 {@code 消息与系统提示估算 + 请求准备预留 > 阈值}，其中
 * 阈值 = 上下文长度 × maxContextLengthRatio，请求准备预留 = max(256, min(2000, 阈值 × 5%))。
 * 这里与拦截器同口径（反射调用其估算方法），找出仍会触发的最大上下文长度并设置为 defaultContextLength。</p>
 */
final class CompressionWindows {
    private CompressionWindows() {
    }

    /** 拦截器口径的消息 Token 估算（含系统提示；不含工具定义与请求准备预留） */
    static int estimateTokens(ContextCompressionInterceptor interceptor, List<ChatMessage> messages, String systemPrompt) {
        try {
            Method method = ContextCompressionInterceptor.class.getDeclaredMethod("estimateTokens", List.class, String.class);
            method.setAccessible(true);
            return (int) method.invoke(interceptor, messages, systemPrompt);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 请求准备预留（与拦截器同口径） */
    static int requestPreparationReserve(ContextCompressionInterceptor interceptor, int threshold) {
        try {
            Method method = ContextCompressionInterceptor.class.getDeclaredMethod(
                    "estimateRequestPreparationReserve", ChatModel.class, int.class);
            method.setAccessible(true);
            return (int) method.invoke(interceptor, null, threshold);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 一次请求的估算总量（消息 + 系统提示 + 请求准备预留），用于与 {@link ContextCompressionInterceptor#getTokenThreshold} 比较 */
    static int requestTokens(ContextCompressionInterceptor interceptor, List<ChatMessage> messages, String systemPrompt) {
        int threshold = interceptor.getTokenThreshold(null);
        return estimateTokens(interceptor, messages, systemPrompt) + requestPreparationReserve(interceptor, threshold);
    }

    /**
     * 把拦截器的默认上下文长度调到「当前消息总 Token 刚好超过阈值」（仍会触发压缩的最大窗口）。
     * 适用于模型未配置 contextLength、非 NATIVE_TOOL 或没有工具定义的测试。
     *
     * @return 设置的上下文长度
     */
    static long triggerJustAbove(ContextCompressionInterceptor interceptor, List<ChatMessage> messages, String systemPrompt) {
        int messageTokens = estimateTokens(interceptor, messages, systemPrompt);
        long lo = 1;            // 满足触发
        long hi = 10_000_000L;  // 不满足触发
        while (hi - lo > 1) {
            long mid = (lo + hi) >>> 1;
            if (triggers(interceptor, mid, messageTokens)) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        interceptor.setDefaultContextLength(lo);
        return lo;
    }

    private static boolean triggers(ContextCompressionInterceptor interceptor, long contextLength, int messageTokens) {
        interceptor.setDefaultContextLength(contextLength);
        int threshold = interceptor.getTokenThreshold(null);
        return messageTokens + requestPreparationReserve(interceptor, threshold) > threshold;
    }
}
