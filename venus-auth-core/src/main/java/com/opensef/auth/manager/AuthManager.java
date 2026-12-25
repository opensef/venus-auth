package com.opensef.auth.manager;

import com.opensef.auth.authc.AuthToken;
import com.opensef.auth.authc.AuthTokenValue;
import com.opensef.auth.authc.TokenAnalysisHandler;
import com.opensef.auth.authc.TokenHandler;
import com.opensef.auth.authz.PermissionHandler;
import com.opensef.auth.cache.Cache;
import com.opensef.auth.config.AuthConfig;
import com.opensef.auth.constant.AuthConstant;
import com.opensef.auth.exception.AuthException;
import com.opensef.auth.exception.NoAuthenticationException;
import com.opensef.auth.exception.NoPermissionException;
import com.opensef.auth.session.AuthSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class AuthManager {

    /**
     * 自动续期窗口比例分母：续期窗口默认为总有效期的 1/6
     */
    private static final long RENEW_WINDOW_DIVISOR = 6L;

    /**
     * 自动续期窗口下限（毫秒）：5分钟
     */
    private static final long MIN_RENEW_WINDOW_MILLIS = 5 * 60 * 1000L;

    /**
     * 自动续期窗口上限（毫秒）：1小时
     */
    private static final long MAX_RENEW_WINDOW_MILLIS = 60 * 60 * 1000L;

    /**
     * 续期窗口安全比例分母：窗口最大不超过总有效期的 1/3，避免短有效期时退化为每次请求都续期
     */
    private static final long SAFE_RENEW_WINDOW_DIVISOR = 3L;

    private TokenHandler tokenHandler;

    private TokenAnalysisHandler tokenAnalysisHandler;

    private PermissionHandler permissionHandler;

    private Cache<Object, Object> cache;

    private AuthConfig authConfig;

    public void init(TokenHandler tokenHandler, TokenAnalysisHandler tokenAnalysisHandler, PermissionHandler permissionHandler,
                     Cache<Object, Object> cache, AuthConfig authConfig) {
        this.tokenHandler = tokenHandler;
        this.tokenAnalysisHandler = tokenAnalysisHandler;
        this.permissionHandler = permissionHandler;
        this.cache = cache;
        this.authConfig = authConfig;
    }

    /**
     * 登录
     *
     * @param loginId 登录唯一标识
     * @return token信息
     */
    public AuthToken login(String loginId) {
        return login(loginId, null, null);
    }

    /**
     * 登录
     *
     * @param loginId 登录唯一标识
     * @param addInfo 附加信息，可将此信息存储到token缓存中
     * @param timeout token有效期（秒）
     * @return token信息
     */
    public AuthToken login(String loginId, Map<String, Object> addInfo, Long timeout) {
        long createdTime = System.currentTimeMillis();
        // 过期时间（毫秒）
        long timeoutMillis;
        if (null == timeout) {
            timeout = authConfig.getTimeout();
            timeoutMillis = expireTime(authConfig.getTimeout());
        } else {
            timeoutMillis = expireTime(timeout);
        }
        long tokenExpireTime = timeoutMillis == AuthConstant.NEVER_EXPIRE
                ? AuthConstant.NEVER_EXPIRE
                : createdTime + timeoutMillis;

        // 创建token
        String token = tokenHandler.createToken();

        // 保存token
        cache.put(genTokenKey(token), new AuthTokenValue(loginId, timeout, createdTime, tokenExpireTime, addInfo), timeoutMillis);

        AuthToken authToken = new AuthToken(token, createdTime, addInfo);

        // 根据loginId获取session，如果存在则更新，不存在则创建
        AuthSession authSession = getSession(loginId);
        if (null == authSession) {
            authSession = new AuthSession();
            authSession.setSessionId(genSessionKey(loginId));
            authSession.setCreatedTime(createdTime);

            ArrayList<String> tokenList = new ArrayList<>();
            tokenList.add(token);
            authSession.setTokenList(tokenList);
        } else {
            if (authSession.getTokenList() == null) {
                authSession.setTokenList(new ArrayList<>());
            }
            authSession.getTokenList().add(token);
        }

        // 清理已过期token，并按所有有效token中最大的剩余有效期更新session过期时间
        refreshSession(authSession, token, timeoutMillis);

        return authToken;
    }

    /**
     * 退出登录<br/>
     * 自动从Header或URL中获取token值
     */
    public void logout() {
        logoutByToken(tokenAnalysisHandler.getToken());
    }

    /**
     * 根据登录唯一标识退出登录，该登录唯一标识对应的全部token均退出
     *
     * @param loginId 登录唯一标识
     */
    public void logout(String loginId) {
        AuthSession authSession = getSession(loginId);
        if (authSession == null) {
            return;
        }

        // 删除session
        cache.remove(authSession.getSessionId());

        // 根据 loginId 退出，删除全部 Token
        if (authSession.getTokenList() != null && !authSession.getTokenList().isEmpty()) {
            // 删除token
            for (String token : authSession.getTokenList()) {
                cache.remove(genTokenKey(token));
            }
        }
    }

    /**
     * 退出登录
     *
     * @param token token
     */
    public void logoutByToken(String token) {
        AuthTokenValue tokenValue = getTokenValue(token);
        if (null == tokenValue) {
            return;
        }

        // 删除token
        cache.remove(genTokenKey(token));

        // 获取session
        AuthSession authSession = getSession(tokenValue.getLoginId());
        if (authSession == null) {
            return;
        }

        // 从session的token列表中移除当前token，并按剩余有效token重新计算session过期时间
        List<String> tokenList = authSession.getTokenList();
        if (tokenList != null) {
            tokenList.remove(token);
        }
        refreshSession(authSession, null, AuthConstant.EXPIRED_DATA_NOT_EXIST);
    }

    /**
     * 获取用户传入的token值
     *
     * @return token值
     */
    public String getToken() {
        return tokenAnalysisHandler.getToken();
    }

    /**
     * 获取当前登录的token值（登录）信息
     *
     * @return token值信息
     */
    public AuthTokenValue getTokenValue() {
        return (AuthTokenValue) cache.get(genTokenKey(tokenAnalysisHandler.getToken()));
    }

    /**
     * 获取token值信息
     *
     * @param token token
     * @return token值信息
     */
    public AuthTokenValue getTokenValue(String token) {
        return (AuthTokenValue) cache.get(genTokenKey(token));
    }

    /**
     * 获取token剩余过期时间<br/>
     * 内存缓存和redis缓存时，数据不存在返回-2；永不过期返回-1；其他值表示剩余过期时间<br>
     *
     * @param token token
     * @return token过期时间（毫秒）
     */
    public Long getTokenExpire(String token) {
        return cache.getExpire(genTokenKey(token));
    }

    /**
     * 获取session信息
     *
     * @param loginId 登录唯一标识
     * @return session信息
     */
    public AuthSession getSession(String loginId) {
        return (AuthSession) cache.get(genSessionKey(loginId));
    }

    /**
     * 获取session信息
     *
     * @param token token
     * @return session信息
     */
    public AuthSession getSessionByToken(String token) {
        if (token == null) {
            throw new AuthException("token不能为空");
        }
        AuthTokenValue authTokenValue = (AuthTokenValue) cache.get(genTokenKey(token));
        if (null != authTokenValue) {
            return getSession(String.valueOf(authTokenValue.getLoginId()));
        } else {
            return null;
        }
    }

    /**
     * 将数据存放到session中，可以设置多个key及对应的数据
     *
     * @param data 数据
     */
    public void setSessionData(String loginId, Object data) {
        AuthSession authSession = getSession(loginId);
        if (null == authSession) {
            return;
        }

        Long expire = cache.getExpire(authSession.getSessionId());
        if (expire == null || expire == AuthConstant.EXPIRED_DATA_NOT_EXIST) {
            return;
        }

        authSession.setData(data);
        cache.put(authSession.getSessionId(), authSession, expire);
    }

    /**
     * 将数据存放到session中，可以设置多个key及对应的数据
     *
     * @param token token
     * @param data  数据
     */
    public <T> void setSessionDataByToken(String token, T data) {
        AuthSession authSession = getSessionByToken(token);
        if (null == authSession) {
            return;
        }

        Long expire = cache.getExpire(authSession.getSessionId());
        if (expire == null || expire == AuthConstant.EXPIRED_DATA_NOT_EXIST) {
            return;
        }

        authSession.setData(data);
        cache.put(authSession.getSessionId(), authSession, expire);
    }

    /**
     * 从session中获取数据
     */
    @SuppressWarnings("unchecked")
    public <T> T getSessionData() {
        AuthSession authSession = getSessionByToken(tokenAnalysisHandler.getToken());
        if (null == authSession) {
            return null;
        }

        return (T) authSession.getData();
    }

    /**
     * 更新token和session的过期时间<br/>
     * 将token和session的剩余有效期重设为timeout毫秒，不修改token创建时配置的有效期
     *
     * @param token   token
     * @param loginId 登录唯一标识
     * @param timeout 新的剩余过期时间（毫秒），-1表示永不过期
     */
    public void updateTokenAndSessionTimeout(String token, String loginId, long timeout) {
        if (token == null || loginId == null || timeout == 0 || timeout < AuthConstant.NEVER_EXPIRE) {
            return;
        }
        AuthTokenValue tokenValue = getTokenValue(token);
        if (tokenValue == null || !loginId.equals(tokenValue.getLoginId())) {
            return;
        }
        renew(token, tokenValue, timeout);
        AuthSession authSession = getSession(loginId);
        if (authSession != null) {
            refreshSession(authSession, token, timeout);
        }
    }

    /**
     * 更新token和session的过期时间<br/>
     * 续期窗口根据token自身有效期自动计算：默认为有效期的1/6，并限制在5分钟到1小时之间，
     * 同时不超过有效期的1/3；仅当剩余有效期不足该窗口时才续期
     */
    public void updateTokenAndSessionTimeout() {
        String token = tokenAnalysisHandler.getToken();
        if (token == null) {
            return;
        }
        AuthTokenValue tokenValue = getTokenValue(token);
        if (tokenValue == null) {
            return;
        }
        renewIfNeeded(token, tokenValue);
    }

    /**
     * 校验登录并触发自动续期，只读取一次token缓存
     *
     * @return true:已登录，false:未登录或token已过期
     */
    public boolean checkLoginAndUpdateTimeout() {
        String token = tokenAnalysisHandler.getToken();
        if (token == null) {
            return false;
        }
        AuthTokenValue tokenValue = getTokenValue(token);
        if (tokenValue == null) {
            return false;
        }

        Long timeout = tokenValue.getTimeout();
        Long expireTime = tokenValue.getExpireTime();
        boolean neverExpire = Objects.equals(timeout, AuthConstant.NEVER_EXPIRE)
                || Objects.equals(expireTime, AuthConstant.NEVER_EXPIRE);
        if (!neverExpire && (expireTime == null || expireTime <= System.currentTimeMillis())) {
            return false;
        }

        renewIfNeeded(token, tokenValue);
        return true;
    }

    private void renewIfNeeded(String token, AuthTokenValue tokenValue) {
        if (tokenValue.getTimeout() == null
                || Objects.equals(tokenValue.getTimeout(), AuthConstant.NEVER_EXPIRE)) {
            return;
        }

        long remainExpire = tokenValue.getExpireTime() - System.currentTimeMillis();
        long timeoutMillis = expireTime(tokenValue.getTimeout());
        long renewWindow = calculateRenewWindow(timeoutMillis);
        if (timeoutMillis <= 0 || remainExpire < 0 || remainExpire > renewWindow) {
            return;
        }
        renew(token, tokenValue, timeoutMillis);
        extendSessionExpire(tokenValue.getLoginId(), timeoutMillis);
    }

    /**
     * 续期token，统一维护缓存TTL和tokenValue中的过期时间
     *
     * @param token         token
     * @param tokenValue    token信息
     * @param timeoutMillis 新的剩余过期时间（毫秒），-1表示永不过期
     */
    private void renew(String token, AuthTokenValue tokenValue, long timeoutMillis) {
        long expireTime = timeoutMillis == AuthConstant.NEVER_EXPIRE
                ? AuthConstant.NEVER_EXPIRE
                : System.currentTimeMillis() + timeoutMillis;
        tokenValue.setExpireTime(expireTime);
        cache.put(genTokenKey(token), tokenValue, timeoutMillis);
    }

    /**
     * 清理session中的过期token，并按所有有效token的最大剩余有效期更新session TTL<br/>
     * 如果session中没有有效token，则删除session
     *
     * @param authSession      session信息
     * @param knownToken       已知剩余有效期的token，可为null
     * @param knownTokenExpire 已知token的剩余有效期（毫秒），-1表示永不过期
     */
    private void refreshSession(AuthSession authSession, String knownToken, long knownTokenExpire) {
        if (authSession == null) {
            return;
        }
        List<String> tokenList = authSession.getTokenList();
        if (tokenList == null || tokenList.isEmpty()) {
            cache.remove(authSession.getSessionId());
            return;
        }

        List<String> validTokens = new ArrayList<>();
        boolean neverExpire = false;
        long maxExpire = AuthConstant.EXPIRED_DATA_NOT_EXIST;
        for (String item : tokenList) {
            long expire;
            if (knownToken != null && knownToken.equals(item)) {
                expire = knownTokenExpire;
            } else {
                Long value = cache.getExpire(genTokenKey(item));
                if (value == null || value == AuthConstant.EXPIRED_DATA_NOT_EXIST) {
                    continue;
                }
                expire = value;
            }
            if (expire == AuthConstant.EXPIRED_DATA_NOT_EXIST) {
                continue;
            }
            validTokens.add(item);
            if (expire == AuthConstant.NEVER_EXPIRE) {
                neverExpire = true;
            } else if (expire > maxExpire) {
                maxExpire = expire;
            }
        }

        if (validTokens.isEmpty()) {
            cache.remove(authSession.getSessionId());
            return;
        }

        authSession.setTokenList(validTokens);
        long sessionTimeout = neverExpire ? AuthConstant.NEVER_EXPIRE : maxExpire;
        cache.put(authSession.getSessionId(), authSession, sessionTimeout);
    }

    /**
     * 延长session过期时间，保证session TTL不小于当前token的TTL，但不缩短已有session的有效期
     */
    private void extendSessionExpire(String loginId, long timeoutMillis) {
        String sessionKey = genSessionKey(loginId);
        if (timeoutMillis == AuthConstant.NEVER_EXPIRE) {
            cache.expire(sessionKey, AuthConstant.NEVER_EXPIRE);
            return;
        }
        Long currentExpire = cache.getExpire(sessionKey);
        if (currentExpire == null
                || currentExpire == AuthConstant.EXPIRED_DATA_NOT_EXIST
                || currentExpire == AuthConstant.NEVER_EXPIRE
                || currentExpire >= timeoutMillis) {
            return;
        }
        cache.expire(sessionKey, timeoutMillis);
    }

    /**
     * 计算自动续期窗口（毫秒）<br/>
     * 规则：窗口 = 有效期 / 6，最小5分钟，最大1小时；为避免短有效期时每次请求都续期，
     * 窗口最多不超过有效期的1/3（有效期不足15分钟时实际窗口会小于5分钟）
     *
     * @param timeoutMillis token总有效期（毫秒）
     * @return 续期窗口（毫秒）
     */
    private long calculateRenewWindow(long timeoutMillis) {
        if (timeoutMillis <= 0) {
            return 0;
        }
        long renewWindow = timeoutMillis / RENEW_WINDOW_DIVISOR;
        renewWindow = Math.max(renewWindow, MIN_RENEW_WINDOW_MILLIS);
        renewWindow = Math.min(renewWindow, MAX_RENEW_WINDOW_MILLIS);
        return Math.min(renewWindow, timeoutMillis / SAFE_RENEW_WINDOW_DIVISOR);
    }

    /**
     * 是否通过认证<br/>
     * 自动从Header或URL中获取token值，根据token做判断
     *
     * @return true/false
     */
    public boolean isLogin() {
        return isLoginByToken(tokenAnalysisHandler.getToken());
    }

    /**
     * 是否通过认证
     *
     * @param loginId 登录唯一标识
     * @return true/false
     */
    public boolean isLogin(String loginId) {
        return cache.isUnExpired(genSessionKey(loginId));
    }

    /**
     * 是否通过认证
     *
     * @param token token
     * @return true/false
     */
    public boolean isLoginByToken(String token) {
        return cache.isUnExpired(genTokenKey(token));
    }

    /**
     * 是否有某个角色
     *
     * @param role 角色
     * @return true/false
     */
    public boolean isHasRole(String role) {
        AuthTokenValue tokenValue = getTokenValue();
        return tokenValue != null && isHasRole(tokenValue.getLoginId(), role);
    }

    /**
     * 是否有某个角色
     *
     * @param loginId 登录唯一标识
     * @param role    角色
     * @return true/false
     */
    public boolean isHasRole(String loginId, String role) {
        List<String> roles = permissionHandler.getRoles(loginId);
        return roles != null && roles.contains(role);
    }

    /**
     * 是否有输入的全部角色
     *
     * @param roles 角色集合
     * @return true/false
     */
    public boolean isHasRoleAnd(List<String> roles) {
        AuthTokenValue tokenValue = getTokenValue();
        return tokenValue != null && isHasRoleAnd(tokenValue.getLoginId(), roles);
    }

    /**
     * 是否有输入的全部角色
     *
     * @param loginId 登录唯一标识
     * @param roles   角色集合
     * @return true/false
     */
    public boolean isHasRoleAnd(String loginId, List<String> roles) {
        List<String> ownedRoles = permissionHandler.getRoles(loginId);
        if (ownedRoles == null || roles == null) {
            return false;
        }
        for (String role : roles) {
            if (!ownedRoles.contains(role)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 是否有输入的全部角色中的其中一个
     *
     * @param roles 角色集合
     * @return true/false
     */
    public boolean isHasRoleOr(List<String> roles) {
        AuthTokenValue tokenValue = getTokenValue();
        return tokenValue != null && isHasRoleOr(tokenValue.getLoginId(), roles);
    }

    /**
     * 是否有输入的全部角色中的其中一个
     *
     * @param loginId 登录唯一标识
     * @param roles   角色集合
     * @return true/false
     */
    public boolean isHasRoleOr(String loginId, List<String> roles) {
        List<String> ownedRoles = permissionHandler.getRoles(loginId);
        if (ownedRoles == null || roles == null) {
            return false;
        }
        for (String role : roles) {
            if (ownedRoles.contains(role)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 是否有某个权限
     *
     * @param permission 权限
     * @return true/false
     */
    public boolean isHasPermission(String permission) {
        AuthTokenValue tokenValue = getTokenValue();
        return tokenValue != null && isHasPermission(tokenValue.getLoginId(), permission);
    }

    /**
     * 是否有某个权限
     *
     * @param loginId    登录唯一标识
     * @param permission 权限
     * @return true/false
     */
    public boolean isHasPermission(String loginId, String permission) {
        List<String> permissions = permissionHandler.getPermissions(loginId);
        return permissions != null && permissions.contains(permission);
    }

    /**
     * 是否有输入的全部权限
     *
     * @param permissions 权限集合
     * @return true/false
     */
    public boolean isHasPermissionAnd(List<String> permissions) {
        AuthTokenValue tokenValue = getTokenValue();
        return tokenValue != null && isHasPermissionAnd(tokenValue.getLoginId(), permissions);
    }

    /**
     * 是否有输入的全部权限
     *
     * @param loginId     登录唯一标识
     * @param permissions 权限集合
     * @return true/false
     */
    public boolean isHasPermissionAnd(String loginId, List<String> permissions) {
        List<String> ownedPermissions = permissionHandler.getPermissions(loginId);
        if (ownedPermissions == null || permissions == null) {
            return false;
        }
        for (String permission : permissions) {
            if (!ownedPermissions.contains(permission)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 是否有输入的全部权限的其中一个
     *
     * @param permissions 权限集合
     * @return true/false
     */
    public boolean isHasPermissionOr(List<String> permissions) {
        AuthTokenValue tokenValue = getTokenValue();
        return tokenValue != null && isHasPermissionOr(tokenValue.getLoginId(), permissions);
    }

    /**
     * 是否有输入的全部权限的其中一个
     *
     * @param loginId     登录唯一标识
     * @param permissions 权限集合
     * @return true/false
     */
    public boolean isHasPermissionOr(String loginId, List<String> permissions) {
        List<String> ownedPermissions = permissionHandler.getPermissions(loginId);
        if (ownedPermissions == null || permissions == null) {
            return false;
        }
        for (String permission : permissions) {
            if (ownedPermissions.contains(permission)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 登录检查，检查不通过抛出异常<br/>
     * 自动从Header或URL中获取token值，根据token做判断
     */
    public void checkLogin() {
        checkLoginByToken(tokenAnalysisHandler.getToken());
    }

    /**
     * 登录检查，检查不通过抛出异常<br/>
     *
     * @param loginId 登录唯一标识
     */
    public void checkLogin(String loginId) {
        if (!isLogin(loginId)) {
            throw new NoAuthenticationException("认证失败");
        }
    }

    /**
     * 登录检查，检查不通过抛出异常
     *
     * @param token token
     */
    public void checkLoginByToken(String token) {
        if (!isLoginByToken(token)) {
            throw new NoAuthenticationException("认证失败");
        }
    }

    /**
     * 角色检查，检查不通过抛出异常
     *
     * @param role 角色
     */
    public void checkRole(String role) {
        if (!isHasRole(role)) {
            throw new NoPermissionException("权限不足");
        }
    }

    /**
     * 角色检查，是否有输入的全部角色，检查不通过抛出异常
     *
     * @param roles 角色集合
     */
    public void checkRoleAnd(List<String> roles) {
        if (!isHasRoleAnd(roles)) {
            throw new NoPermissionException("权限不足");
        }
    }

    /**
     * 角色检查，是否有输入的角色中的其中一个角色，检查不通过抛出异常
     *
     * @param roles 角色集合
     */
    public void checkRoleOr(List<String> roles) {
        if (!isHasRoleOr(roles)) {
            throw new NoPermissionException("权限不足");
        }
    }

    /**
     * 权限检查，检查不通过抛出异常
     *
     * @param permission 权限
     */
    public void checkPermission(String permission) {
        if (!isHasPermission(permission)) {
            throw new NoPermissionException("权限不足");
        }
    }

    /**
     * 权限检查，是否有输入的全部权限，检查不通过抛出异常
     *
     * @param permissions 权限集合
     */
    public void checkPermissionAnd(List<String> permissions) {
        if (!isHasPermissionAnd(permissions)) {
            throw new NoPermissionException("权限不足");
        }
    }

    /**
     * 权限检查，是否有输入的权限中的其中一个权限，检查不通过抛出异常
     *
     * @param permissions 权限集合
     */
    public void checkPermissionOr(List<String> permissions) {
        if (!isHasPermissionOr(permissions)) {
            throw new NoPermissionException("权限不足");
        }
    }


    /**
     * 生成token的key
     *
     * @param token token
     * @return token的key
     */
    public String genTokenKey(String token) {
        return authConfig.getTokenKey() + ":" + token;
    }

    /**
     * 生成session的key
     *
     * @param loginId 登录唯一标识
     * @return session的key
     */
    public String genSessionKey(String loginId) {
        return authConfig.getSessionKey() + ":" + loginId;
    }

    /**
     * 计算到期时间戳，timeout为-1时不做处理，其他值时，将秒转换为毫秒
     *
     * @param timeout 过期时间（秒）
     * @return 到期时间戳
     */
    public long expireTime(long timeout) {
        if (timeout == AuthConstant.NEVER_EXPIRE) {
            return timeout;
        }
        return timeout * 1000;
    }

}
