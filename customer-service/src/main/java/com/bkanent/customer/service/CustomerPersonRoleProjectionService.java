package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.model.CustomerProfileDTO;
import com.bkanent.customer.model.CustomerPersonRoleView;
import com.bkanent.customer.model.CustomerQueryRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import java.util.*;

/** 先验证实际业务源的当前权限，再分组人员。身份关联本身不产生读取权。 */
@Service
public class CustomerPersonRoleProjectionService {
    private final CustomerManagementService profiles;
    private final CustomerPersonStore people;
    private final CustomerIdentityAttestationService identities;
    public CustomerPersonRoleProjectionService(CustomerManagementService profiles,CustomerPersonStore people,
                                                CustomerIdentityAttestationService identities) {
        this.profiles=profiles;this.people=people;this.identities=identities;
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public List<CustomerPersonRoleView> list(String role,String keyword,String intention) {
        validateRole(role);requireProfileRead();
        if("OWNER".equals(role) && StringUtils.hasText(intention)) throw invalid();
        Map<String,List<CustomerPersonRoleView.Source>> grouped=new LinkedHashMap<>();
        // 复用业务档现行真实权限/HR 可见性，筛选条件只限本次角色。
        for(var source:profiles.searchProfiles(new CustomerQueryRequest(role,keyword,null,intention,null,null))) {
            var link=people.visibleRoleSource(source.id(),role);
            if(link.isPresent()) add(grouped,link.get(),source,role);
        }
        requireProfileRead();
        return grouped.entrySet().stream().map(e->view(e.getKey(),role,e.getValue())).toList();
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public CustomerPersonRoleView detail(String personId,String role) {
        validateRole(role);requireProfileRead();
        if(personId==null || !personId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) throw invalid();
        Map<String,List<CustomerPersonRoleView.Source>> grouped=new LinkedHashMap<>();
        for(long sourceId:people.roleSourceIds(personId,role)) {
            var link=people.visibleRoleSource(sourceId,role);
            if(link.isEmpty()) continue;
            try {
                var source=profiles.getProfileForRole(sourceId,role);
                add(grouped,link.get(),source,role);
            } catch(AuthzException denied) {
                // 逐源物理权限，禁止由同人关联返回另一经纪资料或其存在。
                if(denied.code()!=AuthzErrorCode.PERMISSION_DENIED) throw denied;
            }
        }
        requireProfileRead();
        if(grouped.size()!=1 || !grouped.containsKey(personId)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return view(personId,role,grouped.get(personId));
    }

    private void add(Map<String,List<CustomerPersonRoleView.Source>> grouped,CustomerPersonStore.ReadSource link,
                     CustomerProfileDTO source,String role) {
        if(!role.equals(link.role()) || !role.equalsIgnoreCase(source.profileType()) || source.id()==null || source.id()<=0)
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        grouped.computeIfAbsent(link.person(),id->new ArrayList<>()).add(CustomerPersonRoleView.from(source,role));
    }

    private CustomerPersonRoleView view(String id,String role,List<CustomerPersonRoleView.Source> sources) {
        // 共同姓名须有现在确切有效的证据。普通单源仅观察该本人已获准来源；多源失效不猜。
        String name=identities.verifiedNameForPerson(id);
        if(name==null && sources.size()==1 && people.singleSource(id)) name=sources.get(0).personal().name();
        return new CustomerPersonRoleView(id,role,new CustomerPersonRoleView.PersonalBase(name),List.copyOf(sources));
    }

    static void validateRole(String role) {
        if(!"CUSTOMER".equals(role) && !"OWNER".equals(role)) throw invalid();
    }
    private static void requireProfileRead(){
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.read.all")?"customer.read.all":"customer.read");
    }
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
