package com.petshop.config;

import com.petshop.interceptor.AdminInterceptor;
import com.petshop.interceptor.LoginInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new LoginInterceptor())
                .addPathPatterns("/**")
                .excludePathPatterns("/login", "/error", "/favicon.ico", "/favicon.svg",
                        "/css/**", "/js/**", "/vendor/**", "/images/**",
                        // 门店授权外网回跳（演示环境）：浏览器从绒宠社跳回来，会话未必还在；
                        // 安全性由 state 匹配 + 授权码 60 秒一次性保证，等价于本机回跳
                        com.petshop.module.petstore.PetStoreAuthorizeListener.CALLBACK_PATH);

        registry.addInterceptor(new AdminInterceptor())
                .addPathPatterns(
                        "/system/**",
                        "/card-types/**",
                        "/services/save", "/services/*/toggle",
                        "/services/categories/**",
                        "/services/beauty-items/**",
                        "/services/price-rows/**",
                        "/products/new", "/products/save", "/products/*/edit", "/products/*/toggle",
                        "/products/*/stock",
                        "/cards/sell", "/cards/*/void", "/cards/*/extend",
                        "/suppliers/save", "/suppliers/*/toggle",
                        "/purchases/**", "/batches/**", "/stock-takes/**",
                        "/staff/save", "/staff/*/toggle",
                        "/commission-rules/**", "/commissions/settle/**",
                        "/boarding/rooms/**",
                        "/bills/*/cancel");
    }
}
