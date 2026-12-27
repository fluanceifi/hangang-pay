package family.fisa.hangangpaybank.domain.institution.repository;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import family.fisa.hangangpaybank.domain.institution.entity.BankWallet;
import family.fisa.hangangpaybank.domain.institution.entity.Institution;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;

@DataJpaTest
@ActiveProfiles("test")
class BankWalletRepositoryTest {

    @Autowired private BankWalletRepository repository;
    @Autowired private TestEntityManager entityManager;

    @Test
    @DisplayName("같은 주소의 지갑은 두 개 저장할 수 없다")
    void walletAddress_isUnique() {
        Institution institution =
                entityManager.persist(
                        Institution.builder()
                                .institutionCode("020")
                                .institutionName("우리은행")
                                .build());
        repository.saveAndFlush(wallet(institution));

        assertThatThrownBy(() -> repository.saveAndFlush(wallet(institution)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static BankWallet wallet(Institution institution) {
        return BankWallet.builder()
                .institution(institution)
                .walletAddress("0xsame")
                .encryptedPrivateKey("encrypted-key")
                .build();
    }
}
