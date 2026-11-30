package dev.offerflow.overview;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import dev.offerflow.applications.ApplicationModels.Stage;

@Mapper
public interface OverviewMapper {
	record StageCount(Stage stage, long count) {}

	@Select("SELECT stage, COUNT(*) AS count FROM applications WHERE owner_id = #{owner} GROUP BY stage")
	List<StageCount> stages(UUID owner);

	@Select("SELECT COUNT(*) FROM applications WHERE owner_id = #{owner} AND follow_up_date <= #{date}")
	long followUps(@Param("owner") UUID owner, @Param("date") LocalDate date);

	@Select("SELECT COUNT(*) FROM learning_tasks WHERE owner_id = #{owner} AND status IN ('PENDING', 'IN_PROGRESS')")
	long openTasks(UUID owner);
}
