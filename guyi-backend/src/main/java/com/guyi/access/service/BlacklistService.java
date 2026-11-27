package com.guyi.access.service;

import com.guyi.access.entity.Blacklist;
import com.guyi.access.exception.BusinessException;
import com.guyi.access.repository.BlacklistRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class BlacklistService {

    private final BlacklistRepository blacklistRepository;

    public BlacklistService(BlacklistRepository blacklistRepository) {
        this.blacklistRepository = blacklistRepository;
    }

    public List<Blacklist> getAll() {
        return blacklistRepository.findAllByOrderByCreateTimeDesc();
    }

    /** Admin-managed row: appId 0 means it applies to every application. */
    @Transactional
    public boolean addBlacklist(String type, String value, String reason) {
        return addBlacklist(type, value, reason, 0);
    }

    /**
     * @param appId 0 for a global admin row, or the application id for an app-scoped row.
     * @return true when a new row was written, false when this scope already has the value.
     */
    @Transactional
    public boolean addBlacklist(String type, String value, String reason, Integer appId) {
        if (type == null || (!"device".equals(type) && !"ip".equals(type))) {
            throw new BusinessException("黑名单类型无效（仅支持 device 或 ip）");
        }
        if (value == null || value.trim().isEmpty()) {
            throw new BusinessException("黑名单值不能为空");
        }
        String normalized = value.trim();
        if (normalized.length() > 100) {
            throw new BusinessException("黑名单值不能超过 100 个字符");
        }
        int scope = appId == null ? 0 : appId;
        if (scope < 0) {
            throw new BusinessException("应用 ID 无效");
        }
        // The unique key is (app_id, type, value), so the same value may be banned per app.
        if (blacklistRepository.findByTypeAndValueAndAppId(type, normalized, scope).isPresent()) {
            return false;
        }
        Blacklist bl = new Blacklist();
        bl.setAppId(scope);
        bl.setType(type);
        bl.setValue(normalized);
        bl.setReason(reason);
        blacklistRepository.save(bl);
        return true;
    }

    @Transactional
    public void deleteBlacklist(Integer id) {
        blacklistRepository.deleteById(id);
    }

    /**
     * Client-triggered defense only blacklists the device, scoped to the calling application.
     * IP blacklisting stays an admin action: automatically banning the caller's IP also bans
     * everyone behind the same NAT/CGNAT.
     */
    @Transactional
    public void addDeviceBlacklist(String deviceHash, Integer appId, String reason) {
        if (deviceHash == null || deviceHash.trim().isEmpty()) {
            return;
        }
        if (appId == null || appId <= 0) {
            throw new BusinessException("必须指定应用");
        }
        // A global or same-app row already covers this request; an app-specific row for another
        // application must not prevent this app from recording its own ban.
        if (!blacklistRepository.findGlobalOrApp("device", deviceHash.trim(), appId).isEmpty()) {
            return;
        }
        addBlacklist("device", deviceHash, reason, appId);
    }
}
