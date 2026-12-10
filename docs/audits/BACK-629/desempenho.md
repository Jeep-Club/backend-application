# Evidência de latência e capacidade local — BACK-642

**SHA medido:** `2a36266eab43ff1ebf60516dd778e95dee7ad461`. Windows 11, Java 17.0.20, MySQL 8.0.46 em Testcontainers e filesystem local temporário. O perfil `storage-diagnostics` é opt-in. Os dois casos executaram sem falhas, erros ou skips. [Resultados da rodada](./resultados.json).

| Medição | Carga | Mediana | p95 | Resultado |
| --- | --- | ---: | ---: | --- |
| Catálogo local, escrita nova | 50 amostras de 64 KiB por grupo, 10 aquecimentos, ordem embaralhada, uma thread | 328,054 ms | 357,654 ms | Operações de armazenamento em dados sintéticos |
| Catálogo local, reuso | Mesma rodada | 297,090 ms | 338,641 ms | Operações de armazenamento em dados sintéticos |
| HTTP por TCP loopback, corpus sintético PNG/JPEG/WebP | 20 uploads, 2 aquecimentos, concorrência 2, corpos de 1.077.660 a 4.616.257 bytes | 3,506 s | 4,825 s | 20 respostas 201, máximo de 4,827 s |

A diferença residual na mediana do catálogo foi de 30,964 ms. Ela mede todo o caminho interno, incluindo banco e worker local. A comparação HTTP mede capacidade do fluxo completo em um único ambiente. O corpus HTTP é uma carga agregada de upload. O log preserva mediana e p95, com amostragem limitada a essa rodada e sem dados suficientes para estimar falsos positivos ou inferência de presença sob rede e carga representativas.

O histórico da [BACK-599](https://github.com/Jeep-Club/backend-application/blob/829c2b89e91554c0929637c146427c630533c996/docs/architecture/back-599-round1-findings.md) encontrou medianas distintas no catálogo e em HTTP local. No recorte HTTP padrão de 12 amostras por grupo, MockMvc registrou 214/155 ms e TCP loopback registrou 224/161 ms para novos/reuso. A arquitetura e o executor físico evoluíram desde esses ensaios. Os resultados servem como registro do risco inicial. A magnitude da mitigação exige medições comparáveis no mesmo ambiente.

## Mitigação e risco residual

O modelo de ameaça considera um usuário autenticado com direito de upload que observa a duração da própria requisição. A existência de bytes privados no catálogo global é uma informação protegida por D04. A autorização contextual e as identidades lógicas limitam a leitura e a associação de mídia. O trabalho síncrono de custódia determina parte da duração da resposta.

O provider removeu o retorno antecipado para o arquivo preexistente. Os dois caminhos passam por staging privado, sincronização dos bytes, tentativa de hard link e verificação do canônico. A remoção do staging fica condicionada à verificação. O caminho canônico segue único e sua publicação preserva a garantia de não sobrescrita. A mitigação acrescenta I/O e espaço transitório ao reuso. Uma falha preserva o staging para inventário.

Reserva e atualização SQL, espera por locks, cache do filesystem e sucesso ou colisão no hard link ainda podem ter custos diferentes. Respostas de upload mantêm identidade lógica por usuário e cache `no-store`. A feature flag e a homologação da BACK-752 continuam relevantes antes de ativar a capacidade. **Aceite temporal parcial.**
