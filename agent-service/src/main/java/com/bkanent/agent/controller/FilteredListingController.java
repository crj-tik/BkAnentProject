package com.bkanent.agent.controller;

import com.bkanent.agent.milvus.listing.ListingMilvusService;
import com.bkanent.agent.model.rag.ListingRagResponse;
import com.bkanent.agent.security.AgentPrincipalContext;
import com.bkanent.agent.service.AgentPermissionService;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.rag.RagSearchRequest;
import com.bkanent.common.rpc.RagFilteredListingRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("t05-live-candidate & !local")
@RequestMapping("/agent")
public class FilteredListingController {
    private final AgentPrincipalContext principal;
    private final AgentPermissionService permissions;
    private final ListingMilvusService listings;

    @DubboReference(check = false, timeout = 20000, retries = 0)
    private RagFilteredListingRpcService filtered;

    public FilteredListingController(AgentPrincipalContext principal, AgentPermissionService permissions,
                                     ListingMilvusService listings) {
        this.principal = principal;
        this.permissions = permissions;
        this.listings = listings;
    }

    @PostMapping("/rag/listings/query-filtered")
    public ApiResponse<ListingRagResponse> query(@RequestBody RagSearchRequest request) {
        // 与旧入口复用认证主体、操作权限和异常映射，不从请求接收身份。
        String actor = principal.userId();
        return AgentController.guarded(() -> {
            permissions.assertPermission(actor, "agent.rag.listing.query", "listing rag query");
            return ApiResponse.ok(listings.queryFiltered(request, actor, filtered));
        });
    }
}
