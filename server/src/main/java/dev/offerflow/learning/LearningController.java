package dev.offerflow.learning;

import java.net.URI;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.applications.ApplicationModels.Created;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.learning.LearningModels.*;

@RestController
@Validated
@RequestMapping("/api/learning")
public class LearningController {
	private final LearningService learning;
	public LearningController(LearningService learning) { this.learning = learning; }

	@GetMapping("/questions")
	Page<QuestionSummary> questions(Authentication authentication, @RequestParam(required = false) UUID application,
			@RequestParam(required = false) @Size(max = 100) String q, @RequestParam(required = false) @Size(max = 200) String cursor,
			@RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
		return learning.questions(UserPrincipal.require(authentication).id(), application, q, cursor, limit);
	}

	@PostMapping("/questions")
	ResponseEntity<Created> createQuestion(Authentication authentication, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody QuestionInput input) {
		var result = learning.createQuestion(UserPrincipal.require(authentication).id(), key, input);
		return ResponseEntity.created(URI.create("/api/learning/questions/" + result.id())).body(result);
	}

	@GetMapping("/questions/{id}")
	Question question(Authentication authentication, @PathVariable UUID id) {
		return learning.question(UserPrincipal.require(authentication).id(), id);
	}

	@GetMapping("/questions/{id}/answers")
	AnswerPage answers(Authentication authentication, @PathVariable UUID id,
			@RequestParam(required = false) @Min(1) Long before, @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
		return learning.answers(UserPrincipal.require(authentication).id(), id, before, limit);
	}

	@PostMapping("/questions/{id}/answers")
	ResponseEntity<Created> addAnswer(Authentication authentication, @PathVariable UUID id,
			@RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody AnswerInput input) {
		var result = learning.addAnswer(UserPrincipal.require(authentication).id(), id, key, input);
		return ResponseEntity.created(URI.create("/api/learning/questions/" + id + "/answers/" + result.id())).body(result);
	}

	@GetMapping("/questions/{id}/answers/{answer}")
	AnswerRevision answer(Authentication authentication, @PathVariable UUID id, @PathVariable UUID answer) {
		return learning.answer(UserPrincipal.require(authentication).id(), id, answer);
	}

	@GetMapping("/tasks")
	Page<Task> tasks(Authentication authentication, @RequestParam(required = false) TaskFilter status,
			@RequestParam(required = false) UUID application, @RequestParam(required = false) UUID question,
			@RequestParam(required = false) @Size(max = 100) String q, @RequestParam(required = false) @Size(max = 200) String cursor,
			@RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
		return learning.tasks(UserPrincipal.require(authentication).id(), status, application, question, q, cursor, limit);
	}

	@PostMapping("/tasks")
	ResponseEntity<Created> createTask(Authentication authentication, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody TaskInput input) {
		var result = learning.createTask(UserPrincipal.require(authentication).id(), key, input);
		return ResponseEntity.created(URI.create("/api/learning/tasks/" + result.id())).body(result);
	}

	@GetMapping("/tasks/{id}")
	Task task(Authentication authentication, @PathVariable UUID id) {
		return learning.task(UserPrincipal.require(authentication).id(), id);
	}

	@PutMapping("/tasks/{id}")
	Task editTask(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody EditTask input) {
		return learning.editTask(UserPrincipal.require(authentication).id(), id, input);
	}

	@PatchMapping("/tasks/{id}/status")
	Task changeStatus(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody ChangeTaskStatus input) {
		return learning.changeStatus(UserPrincipal.require(authentication).id(), id, input);
	}

	@GetMapping("/tasks/{id}/completions")
	CompletionPage completions(Authentication authentication, @PathVariable UUID id,
			@RequestParam(required = false) @Min(1) Long before, @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
		return learning.completions(UserPrincipal.require(authentication).id(), id, before, limit);
	}
}
