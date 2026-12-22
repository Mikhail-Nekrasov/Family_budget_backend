package fi.haagahelia.accounting.repository;

import fi.haagahelia.accounting.model.User;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserRepository extends JpaRepository<User, Long> {

    User findByUsername(String username);
    User findByAppleSubject(String subject);

    User findByVerifiedEmail(String verifiedEmail);

    boolean existsByVerifiedEmail(String verifiedEmail);
    
}
