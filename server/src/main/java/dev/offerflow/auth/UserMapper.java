package dev.offerflow.auth;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UserMapper {
	record UserRow(UUID id, String username, String passwordHash, String displayName, String timeZone, Instant createdAt) {}

	@Select("""
		SELECT u.id, u.username, u.password_hash, u.display_name, COALESCE(c.time_zone, u.time_zone) AS time_zone, u.created_at
		FROM users u LEFT JOIN calendar_state c ON c.owner_id = u.id WHERE u.username = #{username}
		""")
	UserRow findByUsername(String username);

	@Select("""
		SELECT u.id, u.username, u.display_name, COALESCE(c.time_zone, u.time_zone) AS time_zone
		FROM users u LEFT JOIN calendar_state c ON c.owner_id = u.id WHERE u.id = #{id}
		""")
	UserPrincipal.UserView view(UUID id);

	@Insert("""
		INSERT INTO users (id, username, password_hash, display_name, time_zone, created_at)
		VALUES (#{id}, #{username}, #{passwordHash}, #{displayName}, #{timeZone}, #{createdAt})
		""")
	void insert(UserRow user);
}
