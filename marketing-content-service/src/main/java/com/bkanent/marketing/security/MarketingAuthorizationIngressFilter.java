package com.bkanent.marketing.security;

import com.bkanent.common.authz.AuthzIngressFilter;
import com.bkanent.marketing.config.MarketingAuthorizationProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "marketing.authorization", name = "enabled", havingValue = "true")
public class MarketingAuthorizationIngressFilter extends AuthzIngressFilter {
    public MarketingAuthorizationIngressFilter(MarketingAuthorizationProperties properties) {
        super("/marketing", properties.getAudience(), properties.getMaxBodyBytes(),
                properties.getAuthorityPublicKeys());
    }

    @Override protected boolean shouldNotFilter(jakarta.servlet.http.HttpServletRequest request) {
        // 精确服务路径由独立的 HR 验签控制器承接；关闭时没有路由，不授权任何用户动作。
        if (request.getContextPath().isEmpty()
                && com.bkanent.common.authz.HrHandoffIngress.PATH.equals(request.getRequestURI())) {
            return true;
        }
        // 旧路由仍由网关按其原路径签名；别名也要打开相同的签名域上下文。
        String path = com.bkanent.common.authz.AuthzWireCodec.validatePath(
                request.getRequestURI().substring(request.getContextPath().length()));
        if (path.equals("/promotions") || path.startsWith("/promotions/")) {
            return false;
        }
        return super.shouldNotFilter(request);
    }
}
