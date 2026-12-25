package com.opensef.auth.spring.boot.web;

import com.opensef.auth.AuthUtil;
import com.opensef.auth.exception.NoAuthenticationException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;


public class AuthInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (!AuthUtil.checkLoginAndUpdateTimeout()) {
            throw new NoAuthenticationException("认证失败");
        }
        return true;
    }

}
