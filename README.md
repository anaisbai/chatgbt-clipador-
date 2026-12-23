# Cold-clipador

Aplicativo Android em Kotlin + Jetpack Compose, em desenvolvimento.

## Implementado na base atual
- Projeto Android e compilação automatizada com GitHub Actions.
- Tela de configurações para 480p, 720p e 1080p.
- Seleção de 30 ou 60 FPS e bitrate de 4 a 8 Mbps.
- Configurações são enviadas ao serviço de gravação.
- Captura de tela com MediaProjection e codec H.264.
- Captura de áudio do microfone (com solicitação de permissão) ou gravação sem áudio.
- Pausar, continuar e parar a gravação.
- Bolha flutuante opcional com menu de pausar/continuar e parar, após conceder permissão de sobreposição.
- Exportação do vídeo finalizado para Movies/Cold-clipador na galeria.
- Economia de bateria: limita a gravação a no máximo 720p, 30 FPS e 5 Mbps.
- Aviso de aquecimento/temperatura alta usando o estado térmico do Android quando disponível.
- Teste preliminar de compatibilidade do encoder H.264 e leitura de bateria/modo de economia.
- Tentativa de recuperação na próxima abertura se uma gravação foi interrompida e o MP4 temporário ainda puder ser lido pelo Android.

## Ainda em desenvolvimento
- Clipe circular dos últimos 30 segundos.
- Bolha flutuante com controles durante o jogo.
- Captura de áudio interno e combinação de áudio interno + microfone.
- Recuperação de arquivos interrompidos quando o MP4 não foi finalizado pelo Android; a tentativa automática só consegue recuperar arquivos que ainda sejam legíveis.
- Testes reais de estabilidade, consumo e temperatura no Moto G20.

## Observações
A economia de bateria reduz deliberadamente a qualidade para diminuir a carga do aparelho. Desativá-la permite tentar as configurações selecionadas, mas não garante que o Moto G20 mantenha 1080p/60 FPS sem perdas. O teste de compatibilidade verifica suporte declarado pelo codec, não mede a taxa real de quadros durante uma sessão de jogo.

## Compilar
Abra no Android Studio com JDK 17 e sincronize o Gradle. O workflow do GitHub Actions executa `gradle assembleDebug`.
