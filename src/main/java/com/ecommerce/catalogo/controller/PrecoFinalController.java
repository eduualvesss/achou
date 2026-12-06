package com.ecommerce.catalogo.controller;

import com.ecommerce.catalogo.controller.dto.PrecoFinalResponse;
import com.ecommerce.catalogo.exception.RegraDeNegocioException;
import com.ecommerce.catalogo.service.PrecoFinalService;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/produtos")
public class PrecoFinalController {

    private static final int MAX_QUANTIDADE = 10_000;

    private final PrecoFinalService service;

    public PrecoFinalController(PrecoFinalService service) {
        this.service = service;
    }

    @GetMapping("/{sku}/preco-final")
    public PrecoFinalResponse precoFinal(@PathVariable String sku,
                                         @RequestParam(defaultValue = "1") int quantidade,
                                         @RequestParam(required = false) String cupom) {
        if (quantidade <= 0 || quantidade > MAX_QUANTIDADE) {
            throw new RegraDeNegocioException("Quantidade deve estar entre 1 e " + MAX_QUANTIDADE);
        }
        return service.calcular(sku, quantidade, cupom);
    }
}
