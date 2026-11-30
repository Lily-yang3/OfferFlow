package dev.offerflow.auth;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UserMapper {
	record UserRow(UUID id, String username, String passwordHash, String displayName, String timeZone, Instant createdAt) {}

	@Select("SELECT id, username, password_hash, display_name, time_zone, created_at FROM users WHERE username = #{username}")
	UserRow findByUsername(String username);

	@Select("SELECT id, username, display_name, time_zone FROM users WHERE id = #{id}")
	UserPrincipal.UserView view(UUID id);

	@Insert("""
		INSERT INTO users (id, username, password_hash, display_name, time_zone, created_at)
		VALUES (#{id}, #{username}, #{passwordHash}, #{displayName}, #{timeZone}, #{createdAt})
		""")
	void insert(UserRow user);
}
