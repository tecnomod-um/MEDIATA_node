package org.taniwha.controller;

import org.taniwha.service.jobs.CleaningJobState;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.taniwha.dto.DataCleaningOptionsDTO;
import org.taniwha.dto.CleaningValidationResponseDTO;
import org.taniwha.dto.NormalizationColumnStatsDTO;
import org.taniwha.dto.NormalizationStatsResponseDTO;
import org.taniwha.model.FileCategory;
import org.taniwha.service.DataCleaningService;
import org.taniwha.service.jobs.CleaningProcessingJobs;

import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FileCleaningControllerTest {

    private MockMvc mvc;
    private DataCleaningService dataCleaningService;
    private CleaningProcessingJobs cleaningJobs;
    private final ObjectMapper om = new ObjectMapper();

    @BeforeEach
    void setUp() {
        dataCleaningService = mock(DataCleaningService.class);
        cleaningJobs = new CleaningProcessingJobs();

        mvc = MockMvcBuilders
                .standaloneSetup(new FileCleaningController(dataCleaningService, cleaningJobs))
                .build();
    }

    @Test
    void cleanFile_callsServiceAndReturns200() throws Exception {
        doNothing().when(dataCleaningService).cleanInPlace(any(), any(), any());

        mvc.perform(post("/api/files/clean")
                        .param("category", "DATASETS")
                        .param("name", "file.csv")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        verify(dataCleaningService, times(1))
                .cleanInPlace(eq(FileCategory.DATASETS), eq("file.csv"), any());
    }

    @Test
    void validationDeserializesTypedRowFiltersAndReportsSupport() throws Exception {
        when(dataCleaningService.validateCleaning(any(),anyString(),any()))
                .thenReturn(new CleaningValidationResponseDTO(true,3,2,1,true));
        mvc.perform(post("/api/files/clean/validate").param("category","DATASETS").param("name","cohort.csv")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"filterRows":true,"rowFilter":{"action":"REMOVE","match":"ALL","invalidPolicy":"FAIL",
                        "rules":[{"column":"Age","type":"DECIMAL","operator":"LT","values":["17.000000000000000001"]}]}}
                        """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rowFilterApplied").value(true))
                .andExpect(jsonPath("$.retainedCohortPolicyVersion").value(1));
        var captured=org.mockito.ArgumentCaptor.forClass(DataCleaningOptionsDTO.class);
        verify(dataCleaningService).validateCleaning(eq(FileCategory.DATASETS),eq("cohort.csv"),captured.capture());
        org.assertj.core.api.Assertions.assertThat(captured.getValue().isFilterRows()).isTrue();
        org.assertj.core.api.Assertions.assertThat(captured.getValue().getRowFilter().rules().get(0).values())
                .containsExactly("17.000000000000000001");
    }

    @Test
    void protectedCleaningReturnsPolicyErrorWithoutPublishingTheSmallCohortCount() throws Exception {
        mvc=MockMvcBuilders.standaloneSetup(new FileCleaningController(dataCleaningService,cleaningJobs))
                .setControllerAdvice(new org.taniwha.exception.GlobalExceptionHandler(mock(org.taniwha.service.ErrorLoggingService.class))).build();
        when(dataCleaningService.validateCleaning(any(),anyString(),any()))
                .thenThrow(new org.taniwha.privacy.CleaningDisclosureBlockedException());
        mvc.perform(post("/api/files/clean/validate").param("category","DATASETS").param("name","cohort.csv")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.message").value("Cleaning would retain too few rows. Adjust the cleaning conditions."))
                .andExpect(jsonPath("$.inputRows").doesNotExist()).andExpect(jsonPath("$.outputRows").doesNotExist());
    }

    @Test
    void invalidFilterOptionsAreClientErrorsRatherThanServerFailures() throws Exception {
        when(dataCleaningService.validateCleaning(any(),anyString(),any())).thenThrow(new IllegalArgumentException("Row filter column not found: Age"));
        mvc.perform(post("/api/files/clean/validate").param("category","DATASETS").param("name","cohort.csv")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.message").value("Row filter column not found: Age"));
    }

    @Test
    void malformedAndUnknownEnumPayloadsReturnBadRequest() throws Exception {
        for(String body:new String[]{"{", "{\"filterRows\":true,\"rowFilter\":{\"action\":\"unknown\"}}"}) {
            mvc.perform(post("/api/files/clean/validate").param("category","DATASETS").param("name","cohort.csv")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("Invalid cleaning request. Check the filter types, operators and values."));
        }
        verifyNoInteractions(dataCleaningService);
    }

    @Test
    void saturatedCleaningExecutorReturnsRetryableServiceUnavailable() throws Exception {
        doThrow(new java.util.concurrent.RejectedExecutionException()).when(dataCleaningService).startCleanJob(anyString(),any(),anyString(),any());
        mvc.perform(post("/api/files/clean/start").param("category","DATASETS").param("name","cohort.csv")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.message").value("The node is busy. Please retry cleaning shortly."));
    }

    @Test
    void missingAndInvalidFileParametersReturnBadRequest() throws Exception {
        mvc.perform(post("/api/files/clean/validate").param("name","cohort.csv").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/files/clean/validate").param("name","cohort.csv").param("category","unknown")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(dataCleaningService);
    }

    @Test
    void cleanFile_noBody_callsServiceWithNullOptions() throws Exception {
        doNothing().when(dataCleaningService).cleanInPlace(any(), any(), isNull());

        mvc.perform(post("/api/files/clean")
                        .param("category", "DATASETS")
                        .param("name", "file.csv"))
                .andExpect(status().isOk());
    }

    @Test
    void startCleanFile_returns202WithJobId() throws Exception {
        doNothing().when(dataCleaningService).startCleanJob(anyString(), any(), any(), any());

        mvc.perform(post("/api/files/clean/start")
                        .param("category", "DATASETS")
                        .param("name", "file.csv")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(om.writeValueAsString(new DataCleaningOptionsDTO())))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobId").isString())
                .andExpect(jsonPath("$.accepted").value(true));

        verify(dataCleaningService, times(1))
                .startCleanJob(anyString(), eq(FileCategory.DATASETS), eq("file.csv"), any());
    }

    @Test
    void getNormalizationStats_returnsOnlyColumnAggregates() throws Exception {
        when(dataCleaningService.getNormalizationStats(any(), anyString(), anyList(), any()))
                .thenReturn(new NormalizationStatsResponseDTO(Map.of(
                        "score", new NormalizationColumnStatsDTO(true, 1.0, 9.0, 3, 0)
                )));

        mvc.perform(post("/api/files/clean/normalization-stats")
                        .param("category", "DATASETS")
                        .param("name", "file.csv")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"columns\":[\"score\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns.score.min").value(1.0))
                .andExpect(jsonPath("$.columns.score.max").value(9.0))
                .andExpect(jsonPath("$.columns.score.validCount").value(3));
    }

    @Test
    void getNormalizationStats_allNumericModeAllowsAutomaticColumnDiscovery() throws Exception {
        when(dataCleaningService.getNormalizationStats(any(), anyString(), anyList(), any()))
                .thenReturn(new NormalizationStatsResponseDTO(Map.of()));

        mvc.perform(post("/api/files/clean/normalization-stats")
                        .param("category", "DATASETS")
                        .param("name", "file.csv")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"columns\":[],\"cleaningOptions\":{\"normalizationColumnMode\":\"all_numeric\"}}"))
                .andExpect(status().isOk());
    }

    @Test
    void validateCleanFile_returnsDryRunSummary() throws Exception {
        when(dataCleaningService.validateCleaning(any(), anyString(), any()))
                .thenReturn(new CleaningValidationResponseDTO(true, 4, 3, 2));

        mvc.perform(post("/api/files/clean/validate")
                        .param("category", "DATASETS")
                        .param("name", "file.csv")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"removeDuplicates\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.inputRows").value(4))
                .andExpect(jsonPath("$.outputRows").value(3))
                .andExpect(jsonPath("$.outputColumns").value(2));
    }

    @Test
    void getCleanStatus_unknownJob_returns404() throws Exception {
        mvc.perform(get("/api/files/clean/status/unknown-id"))
                .andExpect(status().isNotFound());
    }

    @Test
    void getCleanStatus_runningJob_returns200WithState() throws Exception {
        String jobId = cleaningJobs.createJob();
        cleaningJobs.update(jobId, 42, "data.csv", "Cleaning...");

        mvc.perform(get("/api/files/clean/status/{jobId}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobId").value(jobId))
                .andExpect(jsonPath("$.state").value("RUNNING"))
                .andExpect(jsonPath("$.percent").value(42))
                .andExpect(jsonPath("$.currentFile").value("data.csv"))
                .andExpect(jsonPath("$.message").value("Cleaning..."));
    }

    @Test
    void getCleanStatus_nullCurrentFileAndMessage_returnsEmptyStrings() throws Exception {
        String jobId = cleaningJobs.createJob();

        mvc.perform(get("/api/files/clean/status/{jobId}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentFile").value(""))
                .andExpect(jsonPath("$.message").value(""));
    }

    @Test
    void getCleanResult_unknownJob_returns404() throws Exception {
        mvc.perform(get("/api/files/clean/result/unknown-id"))
                .andExpect(status().isNotFound());
    }

    @Test
    void getCleanResult_errorState_returns500AndMessage() throws Exception {
        String jobId = cleaningJobs.createJob();
        cleaningJobs.fail(jobId, "Something went wrong");

        mvc.perform(get("/api/files/clean/result/{jobId}", jobId))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("Something went wrong"));
    }

    @Test
    void getCleanResult_errorStateNullMessage_returnsDefaultMessage() throws Exception {
        String jobId = cleaningJobs.createJob();
        cleaningJobs.fail(jobId, null);

        mvc.perform(get("/api/files/clean/result/{jobId}", jobId))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("Cleaning failed."));
    }

    @Test
    void getCleanResult_notDoneState_returns409() throws Exception {
        String jobId = cleaningJobs.createJob();

        mvc.perform(get("/api/files/clean/result/{jobId}", jobId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Cleaning job is not finished yet."));
    }

    @Test
    void getCleanResult_doneState_returns200WithResult() throws Exception {
        String jobId = cleaningJobs.createJob();
        cleaningJobs.complete(jobId, "Cleaning completed successfully.");

        mvc.perform(get("/api/files/clean/result/{jobId}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Cleaning completed successfully."));
    }

    @Test
    void getCleanResult_doneStateNullResult_returnsDefaultMessage() throws Exception {
        String jobId = cleaningJobs.createJob();
        CleaningJobState s = cleaningJobs.getJob(jobId);
        s.setState(CleaningProcessingJobs.State.DONE);
        s.setResult(null);

        mvc.perform(get("/api/files/clean/result/{jobId}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Cleaning completed successfully."));
    }
}
