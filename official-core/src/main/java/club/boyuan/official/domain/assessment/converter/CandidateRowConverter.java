package club.boyuan.official.domain.assessment.converter;

import club.boyuan.official.domain.assessment.dto.CandidateRow;
import club.boyuan.official.persistence.projection.AssessmentCandidateProjection;
import org.mapstruct.Mapper;
import org.mapstruct.ReportingPolicy;
import org.mapstruct.factory.Mappers;

@Mapper(unmappedTargetPolicy = ReportingPolicy.ERROR)
public interface CandidateRowConverter {
    CandidateRowConverter INSTANCE = Mappers.getMapper(CandidateRowConverter.class);

    CandidateRow toView(AssessmentCandidateProjection row);
}
