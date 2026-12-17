package com.bkanent.marketing.campaign;

import com.bkanent.common.model.ApiResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;


@RestController
public class PublicationImageUpdateController {
    private final PublicationImageUpdates updates;

    public PublicationImageUpdateController(PublicationImageUpdates updates) {
        this.updates = updates;
    }

    @GetMapping("/marketing/publication/image-updates")
    public ResponseEntity<ApiResponse<?>> list(@RequestParam(name = "limit", required = false) Integer limit,
                                               @RequestParam(name = "after", required = false) String after) {
        // 无参数保留既有数组契约；分页结果只在显式请求时返回。
        Object result = limit == null && after == null ? updates.forCurrentPublisher()
                : updates.forCurrentPublisherPage(limit == null ? 25 : limit, after);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(result));
    }
}
