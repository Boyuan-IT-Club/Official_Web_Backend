package club.boyuan.official.domain.feedback.converter;

import club.boyuan.official.domain.feedback.dto.FeedbackAdminView;
import club.boyuan.official.persistence.projection.FeedbackAdminProjection;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.ReportingPolicy;
import org.mapstruct.factory.Mappers;

@Mapper(unmappedTargetPolicy = ReportingPolicy.ERROR)
public interface FeedbackAdminViewConverter {
    FeedbackAdminViewConverter INSTANCE = Mappers.getMapper(FeedbackAdminViewConverter.class);

    @Mapping(source = "loginName", target = "username")
    @Mapping(source = "displayName", target = "userName")
    FeedbackAdminView toView(FeedbackAdminProjection row);
}
