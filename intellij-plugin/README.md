# GitLane — IntelliJ IDEA Plugin

VS Code 확장과 동일한 스펙(`../spec/workflow-spec.md`, `.git/gitlane.json`)을 따르는 IntelliJ Platform 2.x 플러그인입니다.

## 요구 환경

* **JDK 21**
* **IntelliJ IDEA** `2024.2+` (`Git4Idea` 번들 플러그인 활성)

> Gradle 자체도 JDK 21로 실행해야 합니다. 기본 JDK가 25 이상이면 Kotlin Gradle 플러그인(2.0.x)이 Java 버전을 인식하지 못해 빌드 시작 단계에서 실패합니다. 이 경우 `JAVA_HOME`을 JDK 21로 지정해 실행하세요.
>
> ```bash
> JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew test   # macOS 예시
> ```

## 주요 구성

* `io.github.parkcg123.gitlane.config.FlowConfig` — `.git/gitlane.json` (및 기존 `.gitlane.json`) 설정 및 유효성 검사 로더
* `io.github.parkcg123.gitlane.naming.BranchNamer` — 로컬 타임존 기반 `YYYYMMDD_작업명` 검증/생성
* `io.github.parkcg123.gitlane.git.GitRunner` & `RepoDiscovery` — `GIT_TERMINAL_PROMPT=0` 기반 안전한 `git` 실행기 및 복합/중첩 저장소 자동 탐색
* `io.github.parkcg123.gitlane.workflow.WorkflowEngine` — 사전 가드레일, 다중 대상(`develop` / `master` / `both`) 병합·배포, 단독 브랜치 삭제, 충돌 복구 상태 머신 및 `PersistentStateComponent` 기반 충돌 컨텍스트 저장
* `io.github.parkcg123.gitlane.ui.IntelliJWorkflowUi` & `RepoSelectionService` — 배경 스레드 안전 다이얼로그, 활성 저장소 추적 및 IntelliJ 네이티브 3-Way Merge(`GitConflictResolver`) 연동
* `io.github.parkcg123.gitlane.ui.FlowStatusBarWidgetFactory` — `GitRepository.GIT_REPO_CHANGE` 및 `FileEditorManagerListener` 구독 기반 단일/복합 통합 상태바 위젯
* `io.github.parkcg123.gitlane.actions.*` — `ProgressManager` (`Task.Backgroundable`) 기반 7개 액션 및 복합 저장소 구분 메뉴(`GitLaneActionGroup`)

## 실행, 테스트 및 빌드

```bash
./gradlew test          # 단위 테스트 및 임시 Git 저장소 통합 테스트
./gradlew runIde        # 테스트용 IntelliJ 샌드박스 IDE 실행
./gradlew buildPlugin   # build/distributions/gitlane-intellij-0.7.0.zip 생성
```

## 메뉴 및 UI 위치

* 상단 메뉴: **Tools → GitLane** / **Git(VCS) → GitLane** (2개 이상 저장소 시 한 화면에 저장소별 구분선으로 표시)
* 하단 상태바: `GitLane: develop (스테이지)` / `GitLane: master (운영)` / `GitLane: <브랜치명>` / `GitLane [<저장소>]: <브랜치> (+N)` / `GitLane: 머지 충돌 중` (클릭 시 빠른 실행 팝업)
