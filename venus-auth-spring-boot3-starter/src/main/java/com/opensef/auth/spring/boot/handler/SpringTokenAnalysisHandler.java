package com.opensef.auth.spring.boot.handler;

import com.opensef.auth.authc.TokenAnalysisHandler;
import com.opensef.auth.spring.boot.web.AuthApplicationContext;
import com.opensef.auth.spring.boot.web.AuthContext;
import com.opensef.auth.spring.boot.web.AuthContextHolder;
import jakarta.servlet.http.HttpServletRequest;

public class SpringTokenAnalysisHandler implements TokenAnalysisHandler {

    private final String tokenName;

    public SpringTokenAnalysisHandler(String tokenName) {
        this.tokenName = tokenName;
    }

    @Override
    public String getToken() {
        HttpServletRequest httpServletRequest = AuthApplicationContext.getHttpServletRequest();
        if (httpServletRequest == null) {
            AuthContext authContext = AuthContextHolder.get();
            if (authContext != null) {
                httpServletRequest = authContext.getRequest();
            }
        }
        if (httpServletRequest == null) {
            return null;
        }
        String token = httpServletRequest.getHeader(tokenName);
        if (token == null || token.isBlank()) {
            token = httpServletRequest.getParameter(tokenName);
        }
        return token;
    }

}
