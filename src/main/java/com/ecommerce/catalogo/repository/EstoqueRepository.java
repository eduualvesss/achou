package com.ecommerce.catalogo.repository;

import com.ecommerce.catalogo.model.Estoque;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface EstoqueRepository extends JpaRepository<Estoque, String> {

    /** Lock pessimista mantido para compatibilidade e inspecoes pontuais. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from Estoque e where e.sku = :sku")
    Optional<Estoque> buscarComLock(@Param("sku") String sku);

    /** Atualizacao atomica de reserva com guarda no WHERE evita lost updates e overselling. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Estoque e set e.quantidadeDisponivel = e.quantidadeDisponivel - :qtd "
            + "where e.sku = :sku and e.quantidadeDisponivel >= :qtd")
    int reservarAtomicamente(@Param("sku") String sku, @Param("qtd") int qtd);

    /** Atualizacao atomica de reposicao com protecao contra overflow inteiro. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Estoque e set e.quantidadeDisponivel = e.quantidadeDisponivel + :qtd "
            + "where e.sku = :sku and e.quantidadeDisponivel <= :maxAllowed")
    int reporAtomicamente(@Param("sku") String sku, @Param("qtd") int qtd, @Param("maxAllowed") int maxAllowed);
}
