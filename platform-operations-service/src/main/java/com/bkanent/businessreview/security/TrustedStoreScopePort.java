package com.bkanent.businessreview.security;
import java.util.Set;
public interface TrustedStoreScopePort {
    StoreScope requireStore(Long requestedStoreId, String operation);
    record StoreScope(long actorId, long storeId, Set<String> operations, long permissionRevision, Long companyId, Long storeOrgId) {
        public StoreScope { operations = Set.copyOf(operations); }
        public StoreScope(long actorId,long storeId,Set<String> operations,long permissionRevision) {
            this(actorId,storeId,operations,permissionRevision,null,null);
        }
    }
}
