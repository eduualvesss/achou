package com.ecommerce.catalogo.integration.model;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Taxonomia oficial de categorias canônicas do Achô (13 slugs em kebab-case),
 * compartilhada entre api-busca, api-filtros e acho-vitrine.
 */
public final class CategoryTaxonomy {

    public static final String OUTROS = "outros";

    public static final List<String> SLUGS = List.of(
            "tecnologia",
            "informatica",
            "computadores",
            "celulares-e-smartphones",
            "games",
            "eletrodomesticos",
            "casa-e-decoracao",
            "audio-e-video",
            "moda",
            "beleza",
            "esporte-e-lazer",
            "ferramentas",
            OUTROS
    );

    private static final Set<String> VALID_SLUGS = Set.copyOf(SLUGS);

    private static final Set<String> GENERIC_CATEGORIES = Set.of(
            "geral", "mlb_catalogo", "amazon_br", "varejo_nacional", "importados", "all", "todas", "outros"
    );

    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("tecnologia", "tecnologia"),
            Map.entry("eletronicos", "tecnologia"),
            Map.entry("eletronico", "tecnologia"),
            Map.entry("cameras", "tecnologia"),
            Map.entry("camera", "tecnologia"),
            Map.entry("informatica", "informatica"),
            Map.entry("hardware", "informatica"),
            Map.entry("perifericos", "informatica"),
            Map.entry("acessorios", "informatica"),
            Map.entry("computadores", "computadores"),
            Map.entry("computador", "computadores"),
            Map.entry("notebooks", "computadores"),
            Map.entry("notebook", "computadores"),
            Map.entry("pcs", "computadores"),
            Map.entry("celulares_e_smartphones", "celulares-e-smartphones"),
            Map.entry("celulares", "celulares-e-smartphones"),
            Map.entry("celular", "celulares-e-smartphones"),
            Map.entry("smartphones", "celulares-e-smartphones"),
            Map.entry("smartphone", "celulares-e-smartphones"),
            Map.entry("telefonia", "celulares-e-smartphones"),
            Map.entry("games", "games"),
            Map.entry("game", "games"),
            Map.entry("consoles", "games"),
            Map.entry("eletrodomesticos", "eletrodomesticos"),
            Map.entry("eletrodomestico", "eletrodomesticos"),
            Map.entry("eletroportateis", "eletrodomesticos"),
            Map.entry("eletroportatil", "eletrodomesticos"),
            Map.entry("casa_e_decoracao", "casa-e-decoracao"),
            Map.entry("casa", "casa-e-decoracao"),
            Map.entry("decoracao", "casa-e-decoracao"),
            Map.entry("moveis", "casa-e-decoracao"),
            Map.entry("casa_e_cozinha", "casa-e-decoracao"),
            Map.entry("audio_e_video", "audio-e-video"),
            Map.entry("audio", "audio-e-video"),
            Map.entry("tv_e_video", "audio-e-video"),
            Map.entry("tv_video", "audio-e-video"),
            Map.entry("moda", "moda"),
            Map.entry("calcados", "moda"),
            Map.entry("vestuario", "moda"),
            Map.entry("beleza", "beleza"),
            Map.entry("beleza_e_perfumaria", "beleza"),
            Map.entry("perfumaria", "beleza"),
            Map.entry("saude", "beleza"),
            Map.entry("esporte_e_lazer", "esporte-e-lazer"),
            Map.entry("esportes_e_lazer", "esporte-e-lazer"),
            Map.entry("esportes", "esporte-e-lazer"),
            Map.entry("esporte", "esporte-e-lazer"),
            Map.entry("fitness", "esporte-e-lazer"),
            Map.entry("ferramentas", "ferramentas"),
            Map.entry("ferramenta", "ferramentas")
    );

    private CategoryTaxonomy() {
    }

    public static String resolve(String rawCategory, String title, String defaultCategory) {
        String normalizedRaw = normalizeKey(rawCategory);
        if (!normalizedRaw.isEmpty() && !GENERIC_CATEGORIES.contains(normalizedRaw)) {
            String dashed = normalizedRaw.replace('_', '-');
            if (VALID_SLUGS.contains(dashed)) {
                return dashed;
            }
            String alias = ALIASES.get(normalizedRaw);
            if (alias != null) {
                return alias;
            }
            String fromRawText = inferFromText(normalizedRaw.replace('_', ' '));
            if (fromRawText != null) {
                return fromRawText;
            }
        }
        String fromTitle = inferFromText(normalizeText(title));
        if (fromTitle != null) {
            return fromTitle;
        }
        String normalizedDefault = normalizeKey(defaultCategory);
        if (!normalizedDefault.isEmpty() && !GENERIC_CATEGORIES.contains(normalizedDefault)) {
            String dashedDefault = normalizedDefault.replace('_', '-');
            if (VALID_SLUGS.contains(dashedDefault)) {
                return dashedDefault;
            }
            String aliasDefault = ALIASES.get(normalizedDefault);
            if (aliasDefault != null) {
                return aliasDefault;
            }
        }
        return OUTROS;
    }

    private static String inferFromText(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        if (containsAny(text, "smartphone", "celular", "iphone", "galaxy s", "galaxy a", "galaxy z",
                "galaxy m", "moto g", "motorola edge", "razr", "redmi", "xiaomi", "poco ")) {
            return "celulares-e-smartphones";
        }
        if (containsAny(text, "playstation", "ps5", "ps4", "xbox", "nintendo", "switch", "rog ally",
                "retroid", "console", "joystick", "gamepad", "controle sem fio")) {
            return "games";
        }
        if (containsAny(text, "notebook", "macbook", "chromebook", "ultrabook", "desktop",
                "pc gamer", "all in one", "all-in-one", "predator helios", "nitro v", "aspire")) {
            return "computadores";
        }
        if (containsAny(text, "smart tv", "televisor", "oled", "qled", "fire tv", "soundbar",
                "caixa de som", "headset", "fone", "earbuds", "airpods", "galaxy buds", "jbl",
                "microfone", "home theater")) {
            return "audio-e-video";
        }
        if (containsAny(text, "monitor", "ssd", "nvme", "placa de video", "geforce", "radeon", "rtx",
                "ryzen", "processador", "memoria ram", "placa-mae", "placa mae", "fonte ", "gabinete",
                "teclado", "mouse", "roteador", "impressora", "webcam", "informatica", "hardware")) {
            return "informatica";
        }
        if (containsAny(text, "geladeira", "refrigerador", "lavadora", "maquina de lavar", "lava e seca",
                "fogao", "cooktop", "micro-ondas", "microondas", "lava-loucas", "ar-condicionado",
                "ar condicionado", "air fryer", "airfryer", "fritadeira", "cafeteira", "aspirador",
                "liquidificador", "batedeira", "panela eletrica", "forno eletrico", "ventilador")) {
            return "eletrodomesticos";
        }
        if (containsAny(text, "kindle", "echo dot", "echo pop", "echo show", "alexa", "smartwatch",
                "smart speaker", "tablet", "galaxy tab", "ipad", "drone", "projetor", "camera", "gopro")) {
            return "tecnologia";
        }
        if (containsAny(text, "furadeira", "parafusadeira", "serra ", "esmerilhadeira", "multimetro",
                "chave de fenda", "ferramenta", "makita", "bosch")) {
            return "ferramentas";
        }
        if (containsAny(text, "bicicleta", "esteira", "ergometrica", "camping", "barraca",
                "garrafa termica", "stanley", "halter", "academia", "esporte", "futebol", "corrida")) {
            return "esporte-e-lazer";
        }
        if (containsAny(text, "skincare", "protetor solar", "perfume", "secador", "chapinha",
                "modelador", "barbeador", "maquiagem", "hidratante", "shampoo", "beleza")) {
            return "beleza";
        }
        if (containsAny(text, "tenis", "sapato", "sandalia", "camiseta", "jaqueta", "calca",
                "moletom", "mochila", "relogio de pulso", "moda", "calcado")) {
            return "moda";
        }
        if (containsAny(text, "colchao", "travesseiro", "sofa", "mesa ", "cadeira", "luminaria",
                "tapete", "edredom", "jogo de cama", "panela", "decoracao", "casa ", "movel", "moveis")) {
            return "casa-e-decoracao";
        }
        return null;
    }

    private static boolean containsAny(String text, String... keywords) {
        for (String kw : keywords) {
            if (text.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return Normalizer.normalize(raw, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT)
                .trim();
    }

    private static String normalizeKey(String raw) {
        String text = normalizeText(raw);
        if (text.isEmpty()) {
            return "";
        }
        return text.replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
    }
}
