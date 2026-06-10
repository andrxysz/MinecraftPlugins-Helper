# Minecraft Dev Server Helper

Plugin para IntelliJ IDEA pensado para acelerar o desenvolvimento de plugins Minecraft.

## Desenvolvimento

Por padrão, o build usa a versão definida em `intellijPlatformVersion` no `gradle.properties`.

Para evitar download da IDE durante desenvolvimento local, passe um caminho instalado:

```powershell
.\gradlew.bat buildPlugin -PlocalIdePath="C:/Program Files/JetBrains/IntelliJ IDEA 2025.3.1.1"
```

O plugin instalado pelo Marketplace não depende desse caminho local; isso vale apenas para compilar/testar o projeto.

## O que temos:

- Tool Window `Minecraft Dev Server` dentro da IDE.
- Seleção de um `spigot.jar` ou `paper.jar` local.
- Preparação automática de um servidor local em `.ed-minecraft-dev/server`.
- `eula.txt` e `server.properties` gerenciados para um ambiente pequeno e rápido.
- Start, stop e restart do servidor pela IDE.
- Console integrado para enviar comandos padrão do servidor.
- Restart automático com debounce quando um novo JAR compilado aparece em `build/libs` ou `target`.
- Cópia automática do JAR mais recente em `build/libs` ou `target` para a pasta `plugins`.
- Botão `Run Client` que tenta executar `gradlew runClient` em projetos Gradle com client de desenvolvimento.
- Fallback do `Run Client` inicia diretamente uma versão instalada do Minecraft Java em `%APPDATA%\.minecraft`, sem abrir o Launcher.

## Como gerar o plugin

```powershell
.\gradlew.bat buildPlugin
```

O ZIP instalável fica em `build/distributions`.

Para instalar na IDE principal, use `Settings > Plugins > Install Plugin from Disk...` e selecione o ZIP gerado.

O painel fica em `View > Tool Windows > Minecraft Dev Server` depois de reiniciar a IDE.

## Observações e vantagens


A conexão automática do Minecraft Java ao servidor depende do tipo de projeto. O botão `Run Client` tenta usar `gradlew runClient` quando essa task existe.

Em projetos Maven de plugin Spigot/Paper, normalmente não existe uma task equivalente a `runClient`.

Nesses casos, o plugin lista as versões instaladas em `%APPDATA%\.minecraft\versions`, inicia a versão selecionada com usuário offline `Dev` e conecta em `localhost:<porta>`.
Se uma versão ainda não estiver baixada, instale/rode essa versão uma vez pelo Launcher oficial para baixar assets e libraries.
