package com.guyi.access.repository;

import com.guyi.access.entity.Blacklist;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.util.Optional;

public interface BlacklistRepository extends JpaRepository<Blacklist, Integer> {

    Optional<Blacklist> findByTypeAndValueAndAppId(String type, String value, Integer appId);

    /**
     * Rows that apply to an app: global rows (appId 0/legacy NULL) plus rows scoped to this app.
     * A list is used instead of Optional because a global and an app-specific row can both exist.
     */
    @Query("SELECT b FROM Blacklist b WHERE b.type = :type AND b.value = :value "
            + "AND (b.appId IS NULL OR b.appId = 0 OR b.appId = :appId)")
    List<Blacklist> findGlobalOrApp(@Param("type") String type,
                                    @Param("value") String value,
                                    @Param("appId") Integer appId);

    List<Blacklist> findAllByOrderByCreateTimeDesc();
}
