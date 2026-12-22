package com.bkanent.agent.controller;

import com.bkanent.agent.security.AgentPrincipalException;
import com.bkanent.common.agent.PermissionErrorCodes;
import com.bkanent.common.model.ApiResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = AgentController.class)
public class AgentPrincipalExceptionHandler {

    @ExceptionHandler(AgentPrincipalException.class)
    public ResponseEntity<ApiResponse<Void>> handlePrincipalException(AgentPrincipalException exception) {
        // SSE 客户端只接受事件流时，拒绝仍返回原 403 JSON，不协商成 500 或建立流。
        return ResponseEntity.status(HttpStatus.FORBIDDEN).contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.fail(PermissionErrorCodes.PERMISSION_DENIED, exception.getMessage()));
    }
}
