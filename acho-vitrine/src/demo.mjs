// Dados fictícios para o modo demonstração (sem API_URL). As datas são geradas a
// cada requisição para que "atualizada há X min" e as contagens regressivas façam
// sentido mesmo com o servidor ligado por horas. Os campos extras (frete, nota,
// Pix, cupom…) imitam o que a API de Filtros fornece; cupons DEMO* não existem.
const rows = [
  {title: 'Fone Bluetooth Studio', store: 'Amazon', category: 'Áudio e vídeo', categorySlug: 'audio-e-video', type: 'Desconto direto', originalPrice: 399.9, price: 259.9, risk: 'BAIXO', heat: 96, riskReason: 'Histórico favorável de avaliações (simulado).', icon: 'headphones', minutesAgo: 4, createdHoursAgo: 1, extra: {freeShipping: true, officialStore: true, rating: 4.8, reviews: 2310, pixPrice: 246.9}},
  {title: 'Smartwatch Active', store: 'Shopee', category: 'Tecnologia', categorySlug: 'tecnologia', type: 'Oferta relâmpago', originalPrice: 249.9, price: 99.9, risk: 'MODERADO', heat: 92, riskReason: 'Poucas vendas e avaliações (simulado).', icon: 'watch', minutesAgo: 12, createdHoursAgo: 3, hoursLeft: 5.4, extra: {rating: 4.1, reviews: 87, stock: 4, installment: '3x de R$ 33,30 sem juros'}},
  {title: 'Teclado mecânico RGB', store: 'Mercado Livre', category: 'Informática', categorySlug: 'informatica', type: 'Desconto direto', originalPrice: 349.9, price: 219.9, risk: 'BAIXO', heat: 89, riskReason: 'Vendedor com reputação favorável (simulada).', icon: 'keyboard', minutesAgo: 27, createdHoursAgo: 72, extra: {freeShipping: true, rating: 4.7, reviews: 640, sold: 1500, installment: '6x de R$ 36,65 sem juros'}},
  {title: 'Cafeteira compacta', store: 'Magalu', category: 'Eletrodomésticos', categorySlug: 'eletrodomesticos', type: 'Cupom', originalPrice: 299.9, price: 189.9, risk: 'INDETERMINADO', heat: 75, riskReason: 'Dados de reputação insuficientes.', icon: 'coffee', minutesAgo: 48, createdHoursAgo: 48, hoursLeft: 30, extra: {couponCode: 'DEMOCAFE'}},
  {title: 'Controle sem fio', store: 'Amazon', category: 'Games', categorySlug: 'games', type: 'Desconto direto', originalPrice: 329.9, price: 229.9, risk: 'BAIXO', heat: 85, riskReason: 'Indicadores favoráveis (simulados).', icon: 'gamepad', minutesAgo: 75, createdHoursAgo: 5, extra: {officialStore: true, rating: 4.9, reviews: 5120, sold: 12000, lowestPrice90d: 229.9, medianPrice30d: 289.9}},
  {title: 'Tênis casual urbano', store: 'Shopee', category: 'Moda', categorySlug: 'moda', type: 'Oferta relâmpago', originalPrice: 199.9, price: 79.9, risk: 'ALTO', heat: 81, riskReason: 'Indicadores negativos do vendedor (simulados).', icon: 'shoe', minutesAgo: 95, createdHoursAgo: 10, hoursLeft: 0.75, extra: {international: true, importTax: 27.5, rating: 3.6, reviews: 41}},
  {title: 'Kit skincare diário', store: 'Mercado Livre', category: 'Beleza', categorySlug: 'beleza', type: 'Cupom', originalPrice: 129.9, price: 89.9, risk: 'MODERADO', heat: 65, riskReason: 'Histórico limitado (simulado).', icon: 'bottle', minutesAgo: 180, createdHoursAgo: 60, extra: {freeShipping: true, pixPrice: 84.9, couponCode: 'DEMOPELE'}},
  {title: 'Monitor 24 polegadas', store: 'Amazon', category: 'Informática', categorySlug: 'informatica', type: 'Desconto direto', originalPrice: 899.9, price: 649.9, risk: 'BAIXO', heat: 82, riskReason: 'Avaliações consistentes (simuladas).', icon: 'monitor', minutesAgo: 2880, createdHoursAgo: 96, extra: {officialStore: true, freeShipping: true, rating: 4.6, reviews: 980, installment: '10x de R$ 64,99 sem juros'}},
];

export function demoSnapshot(now = Date.now(), freshnessHours = 24) {
  const windowMs = Math.max(1, Number(freshnessHours) || 24) * 3600000;
  return rows.map(({minutesAgo, createdHoursAgo, hoursLeft, extra, ...o}, i) => {
    const updatedAtMs = now - minutesAgo * 60000;
    const createdAtMs = now - (createdHoursAgo ?? 1) * 3600000;
    const freshnessBadge = (now - createdAtMs <= windowMs)
      ? 'NOVO'
      : (now - updatedAtMs <= windowMs ? 'ATUALIZADO' : null);
    return {
      id: `demo-${i + 1}`,
      ...o,
      imageUrl: `/images/${o.icon}.webp`,
      createdAt: new Date(createdAtMs).toISOString(),
      updatedAt: new Date(updatedAtMs).toISOString(),
      expiresAt: hoursLeft == null ? null : new Date(now + hoursLeft * 3600000).toISOString(),
      freshnessBadge,
      inStock: true,
      url: null,
      ...extra,
    };
  });
}

export const demo = demoSnapshot();
