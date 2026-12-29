package com.bkanent.businessreview.web;
import com.bkanent.businessreview.service.ReviewListingSourceVerification;
import com.bkanent.common.authz.*;
import com.bkanent.common.model.ApiResponse;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletResponse;

/** 一次本人显式只读核验，固定事实类型、月报版本与原始范围；不创建复盘事项。 */
@RestController
@RequestMapping(ReviewListingSourceScope.PATH)
public final class ReviewListingSourceController {
    private final ReviewListingSourceVerification service;
    public ReviewListingSourceController(ReviewListingSourceVerification service){this.service=service;}
    @GetMapping
    public ApiResponse<ReviewListingSourceVerification.Verification> check(@RequestParam("month")String month,
            @RequestParam("reportId")String reportId,@RequestParam("reportVersion")long reportVersion,@RequestParam("reportDigest")String reportDigest,
            @RequestParam(value="sourceRef",required=false)String sourceRef,@RequestParam(value="sourceVersion",required=false)String sourceVersion,
            @RequestParam(value="sourceDigest",required=false)String sourceDigest,HttpServletResponse response){
        response.setHeader("Cache-Control","no-store");
        final ReviewListingSourceScope.Target target;
        try{target=new ReviewListingSourceScope.Target(month,reportId,reportVersion,reportDigest,sourceRef,sourceVersion,sourceDigest);}
        catch(RuntimeException invalid){throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
        return ApiResponse.ok(service.verify(target));
    }
}
