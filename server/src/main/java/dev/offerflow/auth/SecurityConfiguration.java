package dev.offerflow.auth;

import java.util.Locale;
import java.nio.charset.StandardCharsets;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.authentication.logout.LogoutFilter;
import dev.offerflow.common.ApiErrors;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class SecurityConfiguration {
	@Bean
	PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(12); }

	@Bean
	UserDetailsService userDetailsService(UserMapper users) {
		return username -> {
			var normalized = username.strip().toLowerCase(Locale.ROOT);
			if (!normalized.matches("[a-z0-9._-]{3,48}")) throw new UsernameNotFoundException("Invalid credentials");
			var user = users.findByUsername(normalized);
			if (user == null) throw new UsernameNotFoundException("Invalid credentials");
			return new UserPrincipal(user);
		};
	}

	@Bean
	SecurityFilterChain security(HttpSecurity http, ApiErrors.Writer errors, JsonMapper json) throws Exception {
		http.requestCache(cache -> cache.disable());
		http.addFilterBefore(new ExpectedUserFilter(errors), LogoutFilter.class);
		http.authorizeHttpRequests(authorize -> authorize
			.requestMatchers(HttpMethod.GET, "/api/health", "/api/auth/csrf").permitAll()
			.requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
			.requestMatchers("/api/**").authenticated()
			.anyRequest().denyAll());
		http.exceptionHandling(exceptions -> exceptions
			.authenticationEntryPoint((request, response, error) ->
				errors.error(request, response, 401, "UNAUTHENTICATED", "登录已失效，请重新登录。"))
			.accessDeniedHandler((request, response, error) ->
				errors.error(request, response, 403, error instanceof CsrfException ? "CSRF_INVALID" : "FORBIDDEN", "请求校验失败，请刷新后重试。")));
		http.formLogin(login -> login
			.loginPage("/login")
			.loginProcessingUrl("/api/auth/login")
			.authenticationDetailsSource(request -> {
				var password = request.getParameter("password");
				if (password != null && password.getBytes(StandardCharsets.UTF_8).length > 72) {
					throw new BadCredentialsException("Invalid credentials");
				}
				return new WebAuthenticationDetails(request);
			})
			.successHandler((request, response, authentication) -> {
				response.setContentType("application/json;charset=UTF-8");
				json.writeValue(response.getOutputStream(), UserPrincipal.require(authentication).view());
			})
			.failureHandler((request, response, error) -> {
				if (error instanceof AuthenticationServiceException) {
					errors.error(request, response, 503, "DEPENDENCY_UNAVAILABLE", "登录服务暂不可用，请稍后重试。", true);
				} else {
					errors.error(request, response, 401, "INVALID_CREDENTIALS", "账号或密码不正确。");
				}
			}));
		http.logout(logout -> logout
			.logoutUrl("/api/auth/logout")
			.deleteCookies("OFFERFLOW_SESSION")
			.logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)));
		return http.build();
	}
}
