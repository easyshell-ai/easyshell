package com.easyshell.server.ai.team.repository;
import com.easyshell.server.ai.team.entity.AiTeamIdentity;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
public interface AiTeamIdentityRepository extends JpaRepository<AiTeamIdentity, String> {
    Optional<AiTeamIdentity> findByRegistrationKey(String registrationKey);
}
