package com.bkanent.rag.index;

import java.util.Optional;

/** Storage-owned execution port. Implementations enforce transport deadlines and managed targets. */
public interface IndexSink {
    Backend backend();

    void upsert(IndexDocument document);

    /** 独立房源向量写入需提供本次模型输出摘要。未实现此能力时不执行写入。 */
    default String upsertWithDigest(IndexDocument document) {
        throw new UnsupportedOperationException("当前后端不支持向量摘要");
    }

    void delete(IndexDocument tombstone);

    /** Read the actual stored version/hash, never the writer's cached acknowledgement. */
    Optional<StoredRevision> inspect(String spaceId, String documentId);

    enum Backend { KEYWORD, VECTOR }

    record StoredRevision(long revision, String contentHash, boolean tombstone, String vectorDigest) {
        public StoredRevision(long revision, String contentHash, boolean tombstone) {
            this(revision, contentHash, tombstone, null);
        }
    }
}
