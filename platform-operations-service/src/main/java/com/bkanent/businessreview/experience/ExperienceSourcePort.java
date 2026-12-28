package com.bkanent.businessreview.experience;

import static com.bkanent.businessreview.experience.ExperienceModel.*;

/**
 * 仅受监督的真实服务来源实现；本模块不将公共用户参数、任意文本或个人 Memory 变成来源证明。
 * 适配器必须校验精确业务身份、消息实际接收/交付、来源版本、用途和时限；短证不持久化。
 * 首版尚无具备这些跨域授权的真实适配器，默认不注册伪实现。
 */
public interface ExperienceSourcePort {
    Lease<Candidate> candidate(String opaqueReceipt);
    Lease<Turn> completedTurn(String opaqueReceipt);
    Lease<Context> adviceContext(String opaqueReceipt);
    Lease<Risk> severeRisk(String opaqueReceipt);
    Lease<ReviewPermit> review(String opaqueReceipt);
    Lease<AnalysisStart> analysisStart(String opaqueReceipt);
    Lease<AnalysisResult> analysisResult(String opaqueReceipt);
    Lease<Boolean> current(UseRequest request);
}
