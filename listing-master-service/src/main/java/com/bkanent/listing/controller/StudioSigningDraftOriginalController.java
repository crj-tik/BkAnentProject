package com.bkanent.listing.controller;
import com.bkanent.common.listing.StudioSigningPreparation.Fact;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.StudioSigningAction;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
/** 核实同一工作生成的精确原草稿，不推断最近一笔。 */
@RestController
@ConditionalOnProperty(name="listing.studio.v3.enabled",havingValue="true")
public class StudioSigningDraftOriginalController{
    private final StudioSigningAction source;
    public StudioSigningDraftOriginalController(StudioSigningAction source){this.source=source;}
    @GetMapping("/listings/{id}/signing/drafts/{draftId}")
    public ResponseEntity<ApiResponse<Fact>> read(@PathVariable(name="id") long id,@PathVariable(name="draftId") UUID draft,@RequestParam(name="workId") String work,
        @RequestParam(name="runId") String run,@RequestParam(name="expectedVersion") long v){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(source.readOriginalDraft(id,draft,work,run,v)));}
}
