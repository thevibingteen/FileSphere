package com.filesphere.repository;

import com.filesphere.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/**
 * JpaRepository<User, Long> already gives us save(), findById(), findAll(),
 * deleteById(), etc. for free. We only declare EXTRA queries we need,
 * following Spring Data's naming convention -- Spring reads the method
 * name and auto-generates the SQL, e.g.:
 *   findByEmail(String email)  ->  SELECT * FROM users WHERE email = ?
 */
public interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByEmail(String email);

    boolean existsByEmail(String email);
}
