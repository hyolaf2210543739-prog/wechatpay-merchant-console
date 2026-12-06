package io.github.wxmc.adapter.web.security;

import io.github.wxmc.domain.rbac.Permission;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 接口级权限声明（RBAC）。
 *
 * <p>默认拒绝：没有标注的写接口应由安全配置整体挡住；
 * 任何新增管理端接口都必须显式声明所需权限点，避免"忘了加注解就等于开放"。</p>
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequirePermission {

    Permission value();

    /** 是否要求全部权限（默认任一即可）。 */
    boolean requireAll() default false;
}
