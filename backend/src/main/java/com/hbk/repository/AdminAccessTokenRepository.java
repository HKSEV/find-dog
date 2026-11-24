package com.hbk.repository;

import com.hbk.entity.AdminAccessToken;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AdminAccessTokenRepository extends JpaRepository<AdminAccessToken, String> {
    void deleteByExpiresAtLessThanEqual(long expiresAt);

    @Modifying
    @Query("""
            update AdminAccessToken token set token.expiresAt = :newExpiry, token.rotation = token.rotation + 1
            where token.id = :id and token.adminId = :adminId and token.expiresAt = :expiry
              and token.rotation = :rotation and token.expiresAt > :now
            """)
    int rotate(@Param("id") String id, @Param("adminId") Long adminId, @Param("expiry") long expiry,
            @Param("rotation") long rotation, @Param("newExpiry") long newExpiry, @Param("now") long now);

    @Modifying
    @Query("delete from AdminAccessToken token where token.id = :id")
    void revoke(@Param("id") String id);
}
