package com.bkanent.marketing.campaign;

import com.bkanent.common.model.ApiResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class PublicationImageUpdateController {
    private final PublicationImageUpdates updates;

    public PublicationImageUpdateController(PublicationImageUpdates updates) {
        this.updates = updates;
    }

    @GetMapping("/marketing/publication/image-updates")
    public ResponseEntity<ApiResponse<List<PublicationImageUpdates.Item>>> list() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(updates.forCurrentPublisher()));
    }
}
