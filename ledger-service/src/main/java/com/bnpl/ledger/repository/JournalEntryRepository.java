package com.bnpl.ledger.repository;

import com.bnpl.ledger.domain.JournalEntryEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface JournalEntryRepository extends JpaRepository<JournalEntryEntity, UUID> {

    boolean existsByReversedEntryId(UUID reversedEntryId);

    @Query("SELECT DISTINCT je FROM JournalEntryEntity je " +
           "JOIN FETCH je.lines l " +
           "JOIN FETCH l.account " +
           "WHERE je.referenceId = :referenceId " +
           "ORDER BY je.createdAt ASC")
    List<JournalEntryEntity> findByReferenceIdWithLines(@Param("referenceId") UUID referenceId);

    @Query("SELECT je FROM JournalEntryEntity je " +
           "JOIN FETCH je.lines l " +
           "JOIN FETCH l.account " +
           "WHERE je.id = :id")
    Optional<JournalEntryEntity> findByIdWithLines(@Param("id") UUID id);

    @Query("SELECT je.id FROM JournalEntryEntity je ORDER BY je.id ASC")
    List<UUID> findFirstJournalEntryIdBatch(Pageable pageable);

    @Query("SELECT je.id FROM JournalEntryEntity je WHERE je.id > :lastSeenId ORDER BY je.id ASC")
    List<UUID> findNextJournalEntryIdBatch(@Param("lastSeenId") UUID lastSeenId, Pageable pageable);

    @Query("SELECT DISTINCT je FROM JournalEntryEntity je " +
           "JOIN FETCH je.lines l " +
           "JOIN FETCH l.account " +
           "WHERE je.id IN :ids " +
           "ORDER BY je.id ASC")
    List<JournalEntryEntity> findAllByIdInWithLines(@Param("ids") List<UUID> ids);
}
