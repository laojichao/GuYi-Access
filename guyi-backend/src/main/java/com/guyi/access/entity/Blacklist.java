package com.guyi.access.entity;

import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "blacklists",
        indexes = {
            @Index(name = "idx_bl_type_value", columnList = "type,value")
        },
        uniqueConstraints = {
            @UniqueConstraint(name = "uk_blacklist_app_type_value",
                    columnNames = {"app_id", "type", "value"})
        })
public class Blacklist {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer id;

    /** 0 = global (admin-managed); a positive id scopes the row to one application. */
    @Column(name = "app_id")
    private Integer appId = 0;

    @Column(name = "type", nullable = false, length = 20)
    private String type;

    @Column(name = "value", nullable = false, length = 100)
    private String value;

    @Column(name = "reason", columnDefinition = "TEXT")
    private String reason;

    @Column(name = "create_time", updatable = false)
    private LocalDateTime createTime;

    @PrePersist
    protected void onCreate() {
        this.createTime = LocalDateTime.now();
    }
}
