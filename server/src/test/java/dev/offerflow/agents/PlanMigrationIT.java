package dev.offerflow.agents;

import java.nio.file.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class PlanMigrationIT {
	@Test void v14PreservesAllPriorColumnsChecksumsManualContentUnknownUsageAndPhysicalSlots() throws Exception {
		var url = System.getenv("OFFERFLOW_TEST_DB_URL");
		assertThat(url).matches("jdbc:mysql://127\\.0\\.0\\.1:33077/offerflow_upgrade_plan_migrate_[a-f0-9]{12}\\?.*");
		var user = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_USER"));
		var password = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_PASSWORD"));
		var db = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
		Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration").target("13").cleanDisabled(true).load().migrate();
		var owner = id(); var other = id(); var application = id(); var interview = id(); var asset = id();
		var task = id(); var interviewEvent = id(); var preparationEvent = id(); var reminder = id();
		var agent = id(); var agentInput = id(); var execution = id(); var action = id(); var reservation = id(); var worker = id();
		for (var person : List.of(owner, other)) db.update("""
			INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at)
			VALUES (?,?,'unused-synthetic-hash','Synthetic migration','UTC','2026-01-01')
			""", person, "legacy-plan-" + person);
		db.update("INSERT INTO calendar_state (owner_id,revision,time_zone_confirmed) VALUES (?,9,TRUE)", owner);
		db.update("""
			INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at)
			VALUES (?,?,'Synthetic','Retained role','INTERVIEWING','2026-01-01','2026-01-02')
			""", application, owner);
		db.update("""
			INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at)
			VALUES (?,?,?,'Retained round','PLANNED','2026-01-01','2026-01-02')
			""", interview, owner, application);
		db.update("""
			INSERT INTO assets (id,owner_id,application_id,interview_id,file_name,kind,expected_bytes,object_key,
				upload_state,upload_token,sha256,received_bytes,version,created_at,updated_at,upload_expires_at)
			VALUES (?,?,?,?,'synthetic.pdf','PDF',100,?,'STORED',?,?,100,3,'2026-01-01','2026-01-02','2027-01-01')
			""", asset, owner, application, interview, "synthetic/" + id(), id(), "a".repeat(64));
		db.update("""
			INSERT INTO learning_tasks (id,owner_id,title,notes,application_id,status,version,created_at,updated_at)
			VALUES (?,?,'Retained manual title','Retained autonomous notes',?,'COMPLETED',4,'2026-01-01','2026-01-02')
			""", task, owner, application);
		db.update("""
			INSERT INTO learning_task_completions (owner_id,task_id,task_version,actual_minutes,notes,completed_at)
			VALUES (?,?,4,35,'Retained user completion fact','2026-01-02')
			""", owner, task);
		db.update("""
			INSERT INTO availability_windows (id,owner_id,title,starts_at,ends_at,time_zone,created_at,updated_at)
			VALUES (?,?,'Explicit legacy window','2026-01-01 08:00:00','2026-01-01 20:00:00','UTC','2026-01-01','2026-01-01')
			""", id(), owner);
		db.update("""
			INSERT INTO calendar_events (id,owner_id,title,kind,starts_at,ends_at,time_zone,application_id,interview_id,notes,created_at,updated_at)
			VALUES (?,?,'Retained interview','INTERVIEW','2026-01-01 10:00:00','2026-01-01 11:00:00','UTC',?,?,'Retained round note','2026-01-01','2026-01-01')
			""", interviewEvent, owner, application, interview);
		db.update("""
			INSERT INTO calendar_events (id,owner_id,title,kind,starts_at,ends_at,time_zone,application_id,learning_task_id,deadline_at,notes,created_at,updated_at)
			VALUES (?,?,'Retained preparation','PREPARATION','2026-01-01 14:00:00','2026-01-01 14:30:00','UTC',?,?,
				'2026-01-01 20:00:00','Retained preparation notes','2026-01-01','2026-01-01')
			""", preparationEvent, owner, application, task);
		var reminderJob = job(db, owner, "reminder.prepare", true);
		db.update("""
			INSERT INTO interview_reminder_settings (owner_id,application_id,interview_id,one_hour,version,updated_at)
			VALUES (?,?,?,TRUE,2,'2026-01-01')
			""", owner, application, interview);
		db.update("""
			INSERT INTO interview_reminders (id,owner_id,application_id,interview_id,event_id,event_version,settings_version,
				offset_minutes,starts_at,due_at,state,job_id,generated_at,created_at,updated_at)
			VALUES (?,?,?,?,?,0,2,60,'2026-01-01 10:00:00','2026-01-01 09:00:00','GENERATED',?,
				'2026-01-01 09:30:00','2026-01-01','2026-01-01 09:30:00')
			""", reminder, owner, application, interview, interviewEvent, reminderJob.job());
		db.update("INSERT INTO reminder_runs (id,owner_id,reminder_id,generation,job_id,created_at) VALUES (?,?,?,0,?,'2026-01-01')",
			id(), owner, reminder, reminderJob.job());
		db.update("""
			INSERT INTO notifications (id,owner_id,reminder_id,application_id,interview_id,event_id,event_version,
				company_name,round_name,event_title,starts_at,due_at,offset_minutes,created_at,read_at)
			VALUES (?,?,?,?,?,?,0,'Synthetic','Retained round','Retained notice','2026-01-01 10:00:00',
				'2026-01-01 09:00:00',60,'2026-01-01 09:30:00','2026-01-01 09:31:00')
			""", id(), owner, reminder, application, interview, interviewEvent);
		var agentJob = job(db, owner, AgentService.STEP, false);
		db.update("""
			INSERT INTO agent_runs (id,owner_id,application_id,interview_id,model_version,scenario,version,input_revision,
				execution_sequence,action_sequence,active_millis,unknown_millis,created_at,updated_at)
			VALUES (?,?,?,?,'demo-agent-v1','TIMEOUT_UNKNOWN',3,1,1,1,30000,30000,'2026-01-01','2026-01-02')
			""", agent, owner, application, interview);
		db.update("""
			INSERT INTO agent_inputs (id,owner_id,run_id,revision,content_json,content_sha256,created_at)
			VALUES (?,?,?,1,'{"legacy_private_input":"synthetic"}',?,'2026-01-01')
			""", agentInput, owner, agent, "b".repeat(64));
		db.update("""
			INSERT INTO agent_sources (owner_id,run_id,input_id,asset_id,asset_version,required_source) VALUES (?,?,?,?,3,TRUE)
			""", owner, agent, agentInput, asset);
		db.update("INSERT INTO agent_executions (id,owner_id,run_id,input_id,sequence,job_id,created_at) VALUES (?,?,?,?,1,?,'2026-01-01')",
			execution, owner, agent, agentInput, agentJob.job());
		for (var key : List.of("legacy:global", "legacy:owner", "legacy:request")) {
			db.update("INSERT INTO usage_budgets (budget_key,owner_id,limit_micros,held_micros,call_limit,calls) VALUES (?,?,600000000,1000000,8,1)",
				key, key.equals("legacy:global") ? null : owner);
		}
		db.update("""
			INSERT INTO usage_reservations (id,owner_id,agent_run_id,call_index,job_id,step_id,generation,worker_id,attempt,
				global_key,owner_key,request_key,currency,price_version,unit_price_micros,maximum_units,reserved_micros,state,problem,created_at)
			VALUES (?,?,?,1,?,?,1,?,1,'legacy:global','legacy:owner','legacy:request','DEMO_CREDIT','demo-units-v1',
				1000000,1,1000000,'UNKNOWN','TIMEOUT_UNKNOWN','2026-01-01')
			""", reservation, owner, agent, agentJob.job(), agentJob.step(), worker);
		db.update("""
			INSERT INTO usage_execution_slots (owner_id,job_id,step_id,generation,worker_id,runtime_token) VALUES (?,?,?,1,?,?)
			""", owner, agentJob.job(), agentJob.step(), worker, id());
		db.update("""
			INSERT INTO agent_actions (id,owner_id,run_id,execution_id,input_id,sequence,kind,name,step_id,generation,worker_id,
				reservation_id,state,request_json,summary,problem,allowance_millis,elapsed_millis,started_at,finished_at)
			VALUES (?,?,?,?,?,1,'MODEL','demo-agent-v1',?,1,?,?,'UNKNOWN','{"private_fixture":"retained"}',
				'Retained unknown invocation','TIMEOUT_UNKNOWN',30000,30000,'2026-01-01','2026-01-01 00:00:30')
			""", action, owner, agent, execution, agentInput, agentJob.step(), worker, reservation);
		var columns = new LinkedHashMap<String, String>();
		var rows = new LinkedHashMap<String, List<Map<String, Object>>>();
		for (var table : db.queryForList("""
			SELECT TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA=DATABASE()
				AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME
			""", String.class)) {
			assertThat(table).matches("[a-zA-Z_]+");
			var names = db.queryForList("""
				SELECT COLUMN_NAME FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY ORDINAL_POSITION
				""", String.class, table);
			columns.put(table, String.join(",", names.stream().map(name -> "`" + name + "`").toList()));
			rows.put(table, db.queryForList("SELECT " + columns.get(table) + " FROM `" + table + "` ORDER BY 1"));
		}
		var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
		assertThat(checksums).hasSize(13);
		var flyway = Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration").target("14").cleanDisabled(true).load();
		assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
		rows.forEach((table, before) -> assertThat(db.queryForList("SELECT " + columns.get(table) + " FROM `" + table + "` ORDER BY 1"))
			.as("Every prior column of " + table).isEqualTo(before));
		assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL AND version<>'14' ORDER BY installed_rank")).isEqualTo(checksums);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM calendar_events WHERE reminder_one_hour=FALSE AND reminder_one_day=FALSE AND reminder_settings_version=0", Integer.class)).isEqualTo(2);
		for (var table : List.of("plan_drafts", "plan_confirmations", "plan_submissions", "plan_resources")) {
			assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).isZero();
		}
		assertThat(db.queryForObject("SELECT COUNT(*) FROM usage_execution_slots", Integer.class)).isEqualTo(1);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM usage_reservations WHERE state='UNKNOWN' AND reserved_micros=1000000", Integer.class)).isEqualTo(1);
		assertThatThrownBy(() -> db.update("UPDATE interview_reminders SET owner_id=? WHERE id=?", other, reminder)).isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> db.update("UPDATE notifications SET owner_id=? WHERE reminder_id=?", other, reminder)).isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> db.update("""
			INSERT INTO plan_drafts (id,owner_id,analysis_id,input_id,proposal_action_id,analysis_version,input_sha256,sources_sha256,
				sources_json,calendar_revision,actions_sha256,body_json,created_at,updated_at)
			VALUES (?,?,?,?,?,3,?,?,'{}',9,?,'{}','2026-01-01','2026-01-01')
			""", id(), other, agent, agentInput, action, "b".repeat(64), "c".repeat(64), "d".repeat(64)))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThat(flyway.migrate().migrationsExecuted).isZero();
		Files.writeString(Path.of(System.getenv("OFFERFLOW_AGENT_EVIDENCE_DIR")).resolve("plan-migration.json"),
			JsonMapper.builder().build().writeValueAsString(Map.of("source_binding", System.getenv("OFFERFLOW_AGENT_SOURCE"),
				"source", 13, "target", 14, "prior_checksums_unchanged", checksums,
				"prior_table_row_counts", rows.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().size())),
				"legacy_private_text_and_completion_facts_retained", true, "unknown_and_physical_slot_retained", true,
				"automatic_resource_or_reminder_creation", false, "owner_foreign_keys_enforced", true, "repeat_migrate_executed", 0)));
	}

	private record Job(String job, String step) {}
	private static Job job(JdbcTemplate db, String owner, String operation, boolean complete) {
		var input = id(); var job = id(); var step = id();
		db.update("INSERT INTO job_input_snapshots (id,owner_id,content_hash,content,created_at) VALUES (?,?,?,'{\"synthetic_legacy\":true}','2026-01-01')",
			input, owner, complete ? "e".repeat(64) : "f".repeat(64));
		db.update("""
			INSERT INTO processing_jobs (id,owner_id,operation,processor_version,input_snapshot_id,input_revision,definition_hash,state,request_id,created_at,updated_at)
			VALUES (?,?,?,'legacy-fixture',?,1,?,?,?,'2026-01-01','2026-01-01')
			""", job, owner, operation, input, "c".repeat(64), complete ? "COMPLETED" : "FAILED", id());
		db.update("""
			INSERT INTO job_steps (id,owner_id,job_id,step_order,name,state,attempt,max_attempts,generation,result_id,result_json,created_at,updated_at)
			VALUES (?,?,?,0,?,?,1,3,1,?,?,'2026-01-01','2026-01-01')
			""", step, owner, job, operation, complete ? "COMPLETED" : "FAILED", complete ? id() : null, complete ? "{\"legacy_proof\":true}" : null);
		return new Job(job, step);
	}
	private static String id() { return UUID.randomUUID().toString(); }
}
