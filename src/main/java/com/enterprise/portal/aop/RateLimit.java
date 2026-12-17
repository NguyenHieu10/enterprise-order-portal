package com.enterprise.portal.aop;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Enforces a fixed-window request rate limit per client IP or authenticated user.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RateLimit {

    int maxRequests() default 60;

    long windowSeconds() default 60L;

    String key() default "";

    KeyStrategy keyBy() default KeyStrategy.IP;

    enum KeyStrategy {
        IP,
        USER_OR_IP
    }
}
