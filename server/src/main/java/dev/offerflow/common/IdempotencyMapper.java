package dev.offerflow.common;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface IdempotencyMapper {
	record Replay(String requestHash, UUID resultId) {}

	@Select("""
		SELECT request_hash, result_id FROM idempotency_records
		WHERE owner_id = #{owner} AND operation = #{operation} AND idempotency_key = #{key} FOR UPDATE
		""")
	Replay replay(@Param("owner") UUID owner, @Param("operation") String operation, @Param("key") UUID key);

	@Insert("""
		INSERT INTO idempotency_records (owner_id, operation, idempotency_key, request_hash, result_id, created_at)
		VALUES (#{owner}, #{operation}, #{key}, #{hash}, #{id}, #{now})
		""")
	void claim(@Param("owner") UUID owner, @Param("operation") String operation, @Param("key") UUID key,
		@Param("hash") String hash, @Param("id") UUID id, @Param("now") Instant now);

	@Insert("""
		INSERT INTO idempotency_records (owner_id, operation, idempotency_key, request_hash, result_id, created_at)
		VALUES (#{owner}, #{operation}, #{key}, #{hash}, #{id}, #{now})
		ON DUPLICATE KEY UPDATE request_hash=idempotency_records.request_hash
		""")
	void reserve(@Param("owner") UUID owner, @Param("operation") String operation, @Param("key") UUID key,
		@Param("hash") String hash, @Param("id") UUID id, @Param("now") Instant now);

	@Update("""
		UPDATE idempotency_records SET result_id=#{result}
		WHERE owner_id=#{owner} AND operation=#{operation} AND idempotency_key=#{key} AND result_id=#{reserved}
		""")
	int bindReservedResult(@Param("owner") UUID owner, @Param("operation") String operation, @Param("key") UUID key,
		@Param("reserved") UUID reserved, @Param("result") UUID result);
}
