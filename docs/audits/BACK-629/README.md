# BACK-629 — evidências de implementação e validação

A branch `feature/back-629-media-dedup` partiu da Epic `829c2b89e91554c0929637c146427c630533c996`. A validação local começou em `86bb7ac15d720236e57c2dfbb8e8dcfbd08d6f38` e usou o SHA de código `2a36266eab43ff1ebf60516dd778e95dee7ad461` na rodada final. Este registro foi publicado em um commit documental posterior.

- `73ccbf0e` acrescentou evidência MySQL da primeira reserva concorrente no catálogo e da recuperação de um blob ausente em filesystem descartável.
- `2a36266e` aproximou os caminhos físicos de gravação e reuso com staging e verificação do objeto canônico. O hard link mantém a publicação sem sobrescrita.

## Validação local no SHA de código

| Rodada | Resultado |
| --- | --- |
| `./mvnw.cmd --batch-mode --no-transfer-progress verify` | 2.758 aprovados, dois skips no Windows, zero falhas ou erros. A auditoria contra a base comum com `develop` sinalizou o skip POSIX. |
| `./mvnw.cmd --batch-mode --no-transfer-progress -Pmysql-migrations -DskipUnitTests=true verify` | 639 aprovados em 31 classes, zero falhas, erros e skips. O inventário integral foi reconciliado com os XMLs. |
| MySQL `StorageBlobMySqlIT` | 68 aprovados no gate integral. A evidência abrange corrida de primeira reserva, retry, rollback, falta de confirmação do commit, recuperação física e isolamento lógico. |
| Flyway V13→V24 e M1 | O ensaio em banco descartável preservou o catálogo e sua auditoria. A comparação estática confirmou a ausência de alterações em migrations perante a Epic. |
| Flyway V+1 focal | Dois aprovados com a V28 descartável em `git archive HEAD`. Verificou schema vazio, idempotência e Flyway antes do Hibernate. |
| Publications PostgreSQL | Dispensado pelo solicitante. |

A inspeção F5 recusou a base da Epic. A base comum com `develop` também exigiu uma revisão de risco da V16 anterior à Story. Os resultados locais acima registram os comandos executados e o recorte de cada gate. [Resultados e métodos](./resultados.json).

## Aceite

As regressões locais sustentam a preservação da custódia e do isolamento lógico. A BACK-642 permanece parcial. A diferença residual de latência persiste no catálogo e a medição sob carga local cobre capacidade do upload. Faltam evidência temporal sob condições representativas, CI remoto e revisão independente do SHA integrado para fechar a BACK-629. [Matriz de aceite](./matriz.md) · [Medições](./desempenho.md).

Os logs e XMLs completos permanecem no pacote de evidências do workspace. Este diretório registra os resultados e a identificação dos XMLs usados na auditoria, sem dados de ambiente presentes nos logs.
