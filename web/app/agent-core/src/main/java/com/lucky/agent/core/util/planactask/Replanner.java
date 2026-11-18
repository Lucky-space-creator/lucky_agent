package com.lucky.agent.core.util.planactask;

import com.lucky.agent.common.constant.Phase;
import com.lucky.agent.common.dto.ConversationCtx;
import com.lucky.agent.core.models.dto.EngineRunResult;
import com.lucky.agent.core.runtime.gateway.ModelGateway;

/**
 * 重规划器：计划非法时触发重新规划（R3 闭环）。
 *
 * <p>经 {@link ModelGateway} 调用模型，与 PLAN / ACT 同源享受重试、退避与熔断；
 * 此前直接调用裸 Engine，重规划这一条路径会绕过模型侧韧性。</p>
 */
public class Replanner {

    private final ModelGateway modelGateway;

    public Replanner(ModelGateway modelGateway) {
        this.modelGateway = modelGateway;
    }

    /**
     * 重新规划。
     *
     * @param ctx    会话上下文
     * @param goal   目标
     * @param reason 重新规划原因
     * @return 重规划结果
     */
    public EngineRunResult replan(ConversationCtx ctx, String goal, String reason) {
        return modelGateway.call(ctx.withPhase(Phase.PLAN), Phase.PLAN,
                "上轮计划非法（" + reason + "），请重新产出合法计划：" + goal);
    }
}
