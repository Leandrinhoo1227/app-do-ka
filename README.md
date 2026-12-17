# App do Ka

App Android para a central multimídia Roadstar RS-915BR Prime (Android 13) do Ford Ka 2012 1.6 Zetec Rocam.

## O que ele faz

- **Painel ao vivo** (via adaptador OBD2 Bluetooth, ex.: Vgate iCar Pro 2S): rotação, velocidade, temperatura do motor, tensão da bateria, temperatura do ar, acelerador, pressão do coletor e consumo estimado.
- **Alertas**: motor quente, alternador não carregando, bateria baixa, luz de injeção acesa.
- **Diagnóstico**: lê e apaga códigos de falha, com descrição em português, e tem um terminal para comandos ELM327.
- **Luzes**: controla fitas de LED Bluetooth (tipo ELK-BLEDOM). Tem cor fixa, cor pela rotação (shift light), cor pela temperatura e pisca nos alertas.
- **Garagem**: abastecimentos, consumo real (km/l por combustível), serviços, próxima troca de óleo e pendências. Funciona offline e guarda os dados na própria central.
- **Simulador** para testar tudo sem o adaptador.

## Como instalar na central

1. Cada envio para o branch `main` gera um APK automaticamente (aba **Actions**).
2. Baixe o `app-do-ka.apk` na página **Releases** do repositório.
3. Copie para um pendrive, coloque na central e instale pela opção **Ferramentas → Atual. APK** (ou por um gerenciador de arquivos).
4. As versões novas instalam por cima e mantêm os dados.

## Estrutura

- `app/src/main/assets/www/index.html`: toda a interface (HTML/CSS/JS).
- `app/src/main/java/br/leandro/appdoka/MainActivity.kt`: WebView e ponte JavaScript ↔ Android.
- `app/src/main/java/br/leandro/appdoka/BtHub.kt`: Bluetooth (busca, ELM327 por BLE/clássico e fita de LED).
- `.github/workflows/build.yml`: compila e publica o APK.
