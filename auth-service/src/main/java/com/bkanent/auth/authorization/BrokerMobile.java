package com.bkanent.auth.authorization;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 只做本地号码规范化，不作为登录标识、短信验证或外部实名认证。 */
final class BrokerMobile {
    private BrokerMobile() {}

    static String normalize(String source) {
        if (source == null || source.length() > 48) throw invalid();
        String value=source.strip().replaceAll("[ ()-]", "");
        if (value.matches("1[3-9][0-9]{9}")) value="+86"+value;
        if (!value.matches("\\+[1-9][0-9]{7,14}")
                || value.startsWith("+86") && !value.matches("\\+861[3-9][0-9]{9}")) throw invalid();
        return value;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,"手机号格式无效");
    }
}
