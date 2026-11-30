package club.boyuan.official.persistence.mapper;

import club.boyuan.official.persistence.projection.FeedbackAdminProjection;
import club.boyuan.official.persistence.entity.Feedback;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface FeedbackMapper extends BaseMapper<Feedback> {
    List<FeedbackAdminProjection> selectAdminPage(@Param("category") String category,
                                            @Param("handled") Integer handled,
                                            @Param("offset") int offset,
                                            @Param("limit") int limit);

    long countAdmin(@Param("category") String category, @Param("handled") Integer handled);
}
