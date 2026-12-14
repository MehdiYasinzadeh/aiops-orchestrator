package ir.mehdiyasinzadeh.aiops.repository;

import ir.mehdiyasinzadeh.aiops.entity.IncidentEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface IncidentRepository extends JpaRepository<IncidentEntity, Long> {

    /** An incident is identified by the pair (service, signature): the same exception in two services is two incidents. */
    Optional<IncidentEntity> findByServiceNameAndIncidentSignature(String serviceName, String incidentSignature);

    /**
     * Atomically adds occurrences (single SQL UPDATE, safe under concurrent callers).
     *
     * @return number of rows updated: 0 means the incident does not exist yet
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update IncidentEntity i
               set i.occurrenceCount = i.occurrenceCount + :occurrences,
                   i.lastSeenAt = :seenAt
             where i.serviceName = :serviceName
               and i.incidentSignature = :signature
            """)
    int incrementOccurrence(@Param("serviceName") String serviceName,
                            @Param("signature") String signature,
                            @Param("seenAt") Instant seenAt,
                            @Param("occurrences") int occurrences);

    List<IncidentEntity> findByServiceName(String serviceName);

    boolean existsByServiceNameAndIncidentSignatureAndRootCauseSummaryIsNull(String serviceName, String incidentSignature);

    List<IncidentEntity> findByStatus(String status);

    /** Stores the AI root-cause analysis for an incident. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update IncidentEntity i
               set i.rootCauseSummary = :rootCause,
                   i.actionableRemediation = :remediation,
                   i.diagnosticTurns = :turns
             where i.serviceName = :serviceName
               and i.incidentSignature = :signature
            """)
    int updateAnalysis(@Param("serviceName") String serviceName,
                       @Param("signature") String signature,
                       @Param("rootCause") String rootCause,
                       @Param("remediation") String remediation,
                       @Param("turns") int turns);
}
