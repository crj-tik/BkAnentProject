package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

import static com.bkanent.marketing.draft.DraftImageLibraryService.ShareScope;
import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;

@RestController
@RequestMapping("/marketing/draft-images/library")
public class DraftImageLibraryController {
    private final DraftImageLibraryService library;

    public DraftImageLibraryController(DraftImageLibraryService library) {
        this.library = library;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<List<ImageRef>>> list(@RequestParam(name = "after", required = false) UUID after,
                                                            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        return ok(library.list(after, limit));
    }

    @PostMapping(value = "/imports", consumes = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<ApiResponse<DraftImageLibraryService.PrivateImport>> importPrivate(
            @RequestParam MultiValueMap<String, String> parameters, @RequestBody byte[] bytes) {
        var keys = parameters.get("requestId");
        if (parameters.size() != 1 || keys == null || keys.size() != 1) {
            // 不兼容自报源图、原作者、用途或营销授权字段。
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        return ok(library.importPrivate(keys.get(0), bytes));
    }

    @GetMapping("/imports/{imageUuid}")
    public ResponseEntity<ApiResponse<DraftImageLibraryService.PrivateImport>> importedHead(
            @PathVariable(name = "imageUuid") UUID imageUuid) {
        var imported = library.importedHead(imageUuid);
        return imported == null ? notFound() : ok(imported);
    }

    @GetMapping(value = "/imports/{imageUuid}/versions/{version}/{contentHash}", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> importedPng(@PathVariable(name = "imageUuid") UUID imageUuid,
                                               @PathVariable(name = "version") long version,
                                               @PathVariable(name = "contentHash") String hash) {
        return png(library.importedPng(new ImageRef(imageUuid, version, hash)));
    }

    @GetMapping("/handoff-inventory")
    public ResponseEntity<ApiResponse<DraftImageLibraryService.OwnedImageInventory>> ownedImageInventory(
            @RequestParam(name = "after", required = false) String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ok(library.ownedImageInventory(after, limit));
    }

    @GetMapping("/owned-originals")
    public ResponseEntity<ApiResponse<DraftImageLibraryService.OwnedOriginalPage>> ownedOriginals(
            @RequestParam(name = "after", required = false) UUID after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ok(library.ownedOriginals(after, limit));
    }

    @GetMapping("/{imageUuid}")
    public ResponseEntity<ApiResponse<ImageRef>> current(@PathVariable(name = "imageUuid") UUID imageUuid) {
        var ref = library.current(imageUuid);
        return ref == null ? notFound() : ok(ref);
    }

    @GetMapping(value = "/{imageUuid}/versions/{version}/{contentHash}", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> currentPng(@PathVariable(name = "imageUuid") UUID imageUuid,
                                             @PathVariable(name = "version") long version,
                                             @PathVariable(name = "contentHash") String hash) {
        return png(library.currentPng(new ImageRef(imageUuid, version, hash)));
    }

    @GetMapping("/{imageUuid}/draft")
    public ResponseEntity<ApiResponse<ImageRef>> authoringHead(@PathVariable(name = "imageUuid") UUID imageUuid) {
        return ok(library.authoringHead(imageUuid));
    }

    @GetMapping(value = "/{imageUuid}/draft/versions/{version}/{contentHash}", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> authoringPng(@PathVariable(name = "imageUuid") UUID imageUuid,
                                               @PathVariable(name = "version") long version,
                                               @PathVariable(name = "contentHash") String hash) {
        return png(library.authoringPng(new ImageRef(imageUuid, version, hash)));
    }

    @PutMapping(value = "/{imageUuid}/draft", consumes = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<ApiResponse<ImageRef>> save(@PathVariable(name = "imageUuid") UUID imageUuid,
                                                      @RequestParam(name = "expectedVersion") long expectedVersion,
                                                      @RequestParam(name = "expectedHash") String expectedHash,
                                                      @RequestBody byte[] png) {
        return ok(library.saveEdited(new ImageRef(imageUuid, expectedVersion, expectedHash), png));
    }

    @PostMapping("/{imageUuid}/publish")
    public ResponseEntity<ApiResponse<ImageRef>> publish(@PathVariable(name = "imageUuid") UUID imageUuid,
                                                         @RequestBody Head command) {
        return ok(library.publish(new ImageRef(imageUuid, command.version(), command.contentHash())));
    }

    @PutMapping("/{imageUuid}/scope")
    public ResponseEntity<ApiResponse<ShareScope>> scope(@PathVariable(name = "imageUuid") UUID imageUuid,
                                                         @RequestBody Scope command) {
        return ok(library.setScope(imageUuid, command.scope()));
    }

    @ExceptionHandler(AuthzException.class)
    public ResponseEntity<ApiResponse<Void>> authorizationError(AuthzException failure) {
        String code = failure.code().name();
        return ResponseEntity.status(failure.code().httpStatus()).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(ApiResponse.fail(code, code));
    }

    private static <T> ResponseEntity<ApiResponse<T>> ok(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(value));
    }

    private static <T> ResponseEntity<T> notFound() {
        return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
    }

    private static ResponseEntity<byte[]> png(byte[] bytes) {
        return bytes == null ? notFound() : ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.IMAGE_PNG).header("X-Content-Type-Options", "nosniff").body(bytes);
    }

    public record Head(long version, String contentHash) { }
    public record Scope(ShareScope scope) { }
}
