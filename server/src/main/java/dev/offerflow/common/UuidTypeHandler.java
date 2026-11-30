package dev.offerflow.common;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;

@MappedTypes(UUID.class)
public class UuidTypeHandler extends BaseTypeHandler<UUID> {
	@Override
	public void setNonNullParameter(PreparedStatement statement, int index, UUID value, JdbcType jdbcType) throws SQLException {
		statement.setString(index, value.toString());
	}
	@Override
	public UUID getNullableResult(ResultSet result, String column) throws SQLException { return parse(result.getString(column)); }
	@Override
	public UUID getNullableResult(ResultSet result, int column) throws SQLException { return parse(result.getString(column)); }
	@Override
	public UUID getNullableResult(CallableStatement statement, int column) throws SQLException { return parse(statement.getString(column)); }

	private UUID parse(String value) throws SQLException {
		if (value == null) return null;
		try {
			return UUID.fromString(value);
		} catch (IllegalArgumentException error) {
			throw new SQLException("Stored identifier is not a UUID.", error);
		}
	}
}
