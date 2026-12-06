package com.ecommerce.catalogo.service;

import com.ecommerce.catalogo.exception.EstoqueInsuficienteException;
import com.ecommerce.catalogo.exception.ProdutoInativoException;
import com.ecommerce.catalogo.exception.RegraDeNegocioException;
import com.ecommerce.catalogo.model.Estoque;
import com.ecommerce.catalogo.model.Produto;
import com.ecommerce.catalogo.repository.EstoqueRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class EstoqueService {

    private final EstoqueRepository estoqueRepository;
    private final ProdutoService produtoService;
    private final TransactionTemplate requiresNewTx;

    public EstoqueService(
            EstoqueRepository estoqueRepository,
            ProdutoService produtoService,
            PlatformTransactionManager transactionManager
    ) {
        this.estoqueRepository = estoqueRepository;
        this.produtoService = produtoService;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional(readOnly = true)
    public Estoque consultar(String sku) {
        Produto produto = produtoService.buscarPorSku(sku);
        if (!produto.isAtivo()) {
            throw new ProdutoInativoException(sku);
        }
        return estoqueRepository.findById(sku).orElseGet(() -> new Estoque(produto, 0));
    }

    @Transactional
    public Estoque reservar(String sku, int quantidade) {
        if (quantidade <= 0) {
            throw new RegraDeNegocioException("A quantidade deve ser maior que zero");
        }
        Produto produto = produtoService.buscarPorSku(sku);
        if (!produto.isAtivo()) {
            throw new ProdutoInativoException(sku);
        }
        garantirRegistroInicial(produto);
        int updated = estoqueRepository.reservarAtomicamente(sku, quantidade);
        if (updated == 0) {
            int disponivel = estoqueRepository.findById(sku).map(Estoque::getQuantidadeDisponivel).orElse(0);
            throw new EstoqueInsuficienteException(sku, disponivel, quantidade);
        }
        return estoqueRepository.findById(sku).orElseThrow();
    }

    @Transactional
    public Estoque repor(String sku, int quantidade) {
        if (quantidade <= 0) {
            throw new RegraDeNegocioException("A quantidade deve ser maior que zero");
        }
        Produto produto = produtoService.buscarPorSku(sku);
        if (!produto.isAtivo()) {
            throw new ProdutoInativoException(sku);
        }
        garantirRegistroInicial(produto);
        int maxAllowed = Integer.MAX_VALUE - quantidade;
        int updated = estoqueRepository.reporAtomicamente(sku, quantidade, maxAllowed);
        if (updated == 0) {
            throw new RegraDeNegocioException("Overflow na quantidade de estoque");
        }
        return estoqueRepository.findById(sku).orElseThrow();
    }

    /** Isola a criacao inicial em REQUIRES_NEW para evitar envenenar a transacao em corrida de primeiro acesso. */
    private void garantirRegistroInicial(Produto produto) {
        if (estoqueRepository.existsById(produto.getSku())) {
            return;
        }
        try {
            requiresNewTx.executeWithoutResult(status -> {
                if (!estoqueRepository.existsById(produto.getSku())) {
                    estoqueRepository.saveAndFlush(new Estoque(produto, 0));
                }
            });
        } catch (DataIntegrityViolationException ignored) {
            // Outra transacao concorrente ja inseriu o registro inicial com sucesso.
        }
    }
}
