package com.bkanent.media.client;

import java.util.List;

/**
 * 图片生成客户端接口。
 */
public interface MediaImageGenerationClient {

    /** Generate one file per supplied angle; throw ProviderFailure for retry-eligible provider errors. */
    List<GeneratedMediaFile> generateListingImages(Long listingId, String prompt, List<String> angles);

    final class ProviderFailure extends IllegalStateException {
        public ProviderFailure(String message) {
            super(message);
        }

        public ProviderFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
