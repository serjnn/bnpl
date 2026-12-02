package com.bnpl.common.security;

public final class BnplSecurityRoles {

    private BnplSecurityRoles() {}

    public static final String AUTHORIZATION_HEADER = "Authorization";
    public static final String BEARER_PREFIX = "Bearer ";

    public static final String ROLE_INTERNAL_SERVICE = "ROLE_INTERNAL_SERVICE";
    public static final String ROLE_ADMIN = "ROLE_ADMIN";

    public static final String INTERNAL_SERVICE = "INTERNAL_SERVICE";
    public static final String ADMIN = "ADMIN";
}
