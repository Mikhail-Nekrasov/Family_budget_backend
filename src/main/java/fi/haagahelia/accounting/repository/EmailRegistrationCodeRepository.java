package fi.haagahelia.accounting.repository;

import java.util.Optional;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import fi.haagahelia.accounting.model.EmailRegistrationCode;

public interface EmailRegistrationCodeRepository extends JpaRepository<EmailRegistrationCode, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<EmailRegistrationCode> findByEmail(String email);
}
