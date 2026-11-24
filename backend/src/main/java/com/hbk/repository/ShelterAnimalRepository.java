package com.hbk.repository;


import com.hbk.domain.ShelterStatus;
import com.hbk.entity.ShelterAnimal;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;


public interface ShelterAnimalRepository extends JpaRepository<ShelterAnimal, Long> {

    List<ShelterAnimal> findByStatus(ShelterStatus status);

    // SQLite는 SELECT FOR UPDATE를 지원하지 않아 첫 SQL을 쓰기 문으로 실행합니다.
    @Modifying
    @Query("update ShelterAnimal a set a.status = a.status where a.id = :id")
    void lockById(@Param("id") Long id);

    @Modifying
    @Query("""
            update ShelterAnimal a set a.status = a.status
            where a.id = (select application.shelterAnimal.id from AdoptionApplication application where application.id = :id)
            """)
    void lockByApplicationId(@Param("id") Long id);

}
