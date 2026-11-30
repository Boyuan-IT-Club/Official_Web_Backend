package club.boyuan.official.domain.admission.service;

import club.boyuan.official.domain.admission.dto.PreAdmissionBatchRequestDTO;
import club.boyuan.official.domain.admission.dto.PreAdmissionListResponseDTO;
import club.boyuan.official.domain.admission.dto.PreAdmissionMutationResponseDTO;
import club.boyuan.official.domain.admission.dto.PreAdmissionRemoveRequestDTO;

public interface PreAdmissionService {
    PreAdmissionListResponseDTO list(Integer cycleId, String name, String department, Integer page, Integer size);
    PreAdmissionMutationResponseDTO save(PreAdmissionBatchRequestDTO request);
    PreAdmissionMutationResponseDTO remove(PreAdmissionRemoveRequestDTO request);
    int finalizeCycle(Integer cycleId);
}
