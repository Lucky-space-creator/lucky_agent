package com.lucky.agent.core.util.compact;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 五级压缩流水线实现（D16 / §4.13）。
 *
 * <p>组合 Microcompact（裁剪）→ Snip（滑动窗口）→ Reactive（摘要下沉），全程由
 * {@link PreservedSegment} 保全系统提示/最近 N 轮/关键结果；压缩连续失败由
 * {@link TokenCircuitBreaker} 熔断，转兜底（返回原消息，不无限重试）。</p>
 */
public class FiveLevelCompactionPipeline implements CompactionPipeline {

    private final MicrocompactStrategy microcompact;
    private final SnipStrategy snip;
    private final ReactiveCompactStrategy reactive;
    private final PreservedSegment preserved;
    private final TokenCircuitBreaker breaker;
    private final int keepRecentTurns;

    public FiveLevelCompactionPipeline(int maxToolResultLength, int keepRecentTurns,
                                       int summaryLength, int failureThreshold) {
        this.microcompact = new MicrocompactStrategy(maxToolResultLength);
        this.snip = new SnipStrategy(keepRecentTurns);
        this.reactive = new ReactiveCompactStrategy(summaryLength);
        this.preserved = new PreservedSegment(keepRecentTurns);
        this.breaker = new TokenCircuitBreaker(failureThreshold);
        this.keepRecentTurns = keepRecentTurns;
    }

    @Override
    public List<ChatMessage> compact(List<ChatMessage> messages, Map<String, Object> context) {
        if (messages == null || messages.isEmpty()) {
            return messages;
        }
        // 熔断打开 → 兜底：不再重试压缩，但也不能把原样（可能已超限）的历史直接发出去
        if (breaker.isOpen()) {
            return hardTruncate(messages);
        }
        try {
            List<ChatMessage> step1 = microcompact.apply(messages, context);
            List<ChatMessage> step2 = snip.apply(step1, context);
            List<ChatMessage> step3 = reactive.apply(step2, context);
            // 保全校验：确保 preservedSegment 未被丢弃
            List<ChatMessage> finalMsg = ensurePreserved(step3, messages);
            breaker.onSuccess();
            return finalMsg;
        } catch (Exception e) {
            breaker.onFailure();
            // 降级：四级压缩整体失败时，至少做条数级硬截断。
            // 此前直接返回原消息，等于「压缩失败 → 把可能超限的全量历史发给模型」，
            // 既会 API 拒绝，也会让下一次调用再次超限（自我放大）。
            return hardTruncate(messages);
        }
    }

    /**
     * 条数级硬截断兜底（最后一层，只在压缩异常/熔断时使用）。
     *
     * <p>保留全部 System 提示 + 最近 {@code keepRecentTurns} 条消息；若窗口首条是
     * 工具结果，则向前回退到它的 AI 消息，避免出现「孤儿 tool_result」导致下一次
     * 带 tools 请求 400。注意这是**条数**兜底，不保证 token 上限——单条超大内容仍需
     * Microcompact 处理，故尽力而为、异常时退回原消息。</p>
     */
    List<ChatMessage> hardTruncate(List<ChatMessage> messages) {
        if (messages == null || messages.size() <= keepRecentTurns + 1) {
            return messages;
        }
        try {
            List<ChatMessage> result = new ArrayList<>();
            for (ChatMessage m : messages) {
                if (m instanceof SystemMessage) {
                    result.add(m);
                }
            }
            int from = Math.max(0, messages.size() - Math.max(1, keepRecentTurns));
            from = alignToolBoundary(messages, from);
            for (int i = from; i < messages.size(); i++) {
                ChatMessage m = messages.get(i);
                if (!(m instanceof SystemMessage)) {
                    result.add(m);
                }
            }
            return result.isEmpty() ? messages : result;
        } catch (RuntimeException e) {
            return messages;
        }
    }

    /** 窗口起点落在工具结果上时向前回退，保证 tool_result 前面有发起它的 AI 消息。 */
    private int alignToolBoundary(List<ChatMessage> messages, int from) {
        int i = from;
        while (i > 0 && messages.get(i) instanceof ToolExecutionResultMessage) {
            i--;
        }
        return i;
    }

    /** 保全段校验：若压缩后丢失了应保全的消息，从原消息补回。 */
    private List<ChatMessage> ensurePreserved(List<ChatMessage> compacted, List<ChatMessage> original) {
        int from = preserved.recentFromIndex(original);
        List<ChatMessage> result = new ArrayList<>(compacted);
        for (int i = 0; i < original.size(); i++) {
            ChatMessage om = original.get(i);
            if (preserved.shouldPreserve(om, i >= from) && !result.contains(om)) {
                result.add(om);
            }
        }
        return result;
    }

    public TokenCircuitBreaker breaker() {
        return breaker;
    }
}
