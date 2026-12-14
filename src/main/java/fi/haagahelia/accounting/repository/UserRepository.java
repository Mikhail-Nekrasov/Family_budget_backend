package fi.haagahelia.accounting.repository;

import fi.haagahelia.accounting.model.User;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserRepository extends JpaRepository<User, Long> {

    User findByUsername(String username);

    boolean existsByVerifiedEmail(String verifiedEmail);
    
}
