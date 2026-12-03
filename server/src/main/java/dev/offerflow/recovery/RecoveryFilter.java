package dev.offerflow.recovery;

import java.io.IOException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import dev.offerflow.common.ApiErrors;

@Component
@ConditionalOnWebApplication
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RecoveryFilter extends OncePerRequestFilter {
	private static final Logger log = LoggerFactory.getLogger(RecoveryFilter.class);
	private final RecoveryJournal journal;
	private final ApiErrors.Writer errors;

	public RecoveryFilter(RecoveryJournal journal, ApiErrors.Writer errors) {
		this.journal = journal; this.errors = errors;
	}

	@Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws IOException, ServletException {
		try {
			journal.assertReady();
		} catch (RecoveryJournal.Blocked failure) {
			log.atWarn().addKeyValue("event", "recovery_access_blocked")
				.addKeyValue("error_type", failure.getClass().getSimpleName()).log("Business access remains closed.");
			errors.error(request, response, 503, "RECOVERY_REQUIRED", "恢复核对尚未完成，暂不能访问业务；请由本机管理者检查恢复记录。");
			return;
		} catch (DataAccessException failure) {
			log.atWarn().addKeyValue("event", "recovery_check_unavailable")
				.addKeyValue("error_type", failure.getClass().getSimpleName()).log("Recovery readiness could not be checked.");
			errors.error(request, response, 503, "DEPENDENCY_UNAVAILABLE", "服务暂时不可用，请稍后重试。", true);
			return;
		}
		chain.doFilter(request, response);
	}
}
