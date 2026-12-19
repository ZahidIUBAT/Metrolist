.DEFAULT_GOAL := help

.PHONY: help
help:
	@echo "Available targets:"
	@echo "  deps                 Install Java 21 (SDKMAN) and Android SDK"
	@echo "  android-debug         Assemble Android debug APK"
	@echo "  android-debug-clean   Clean and assemble Android debug APK"
	@echo "  android-release       Assemble Android release APK"
	@echo "  android-release-clean Clean and assemble Android release APK"
	@echo "  test                 Run all unit tests"
	@echo "  lint                 Run ktlint checks"
	@echo "  format               Format Kotlin files with ktlint"
	@echo "  clean                 Clean Gradle build artifacts"
	@echo "  clean-all             Clean Gradle build artifacts and caches"

.PHONY: deps
deps:
	./scripts/deps.sh

.PHONY: android-debug android-debug-clean android-release android-release-clean
android-debug:
	./gradlew :androidApp:assembleStandardDebug

android-debug-clean:
	./gradlew clean :androidApp:assembleStandardDebug

android-release:
	./gradlew :androidApp:assembleStandardRelease

android-release-clean:
	./gradlew clean :androidApp:assembleStandardRelease

.PHONY: test lint format
test:
	./gradlew test

lint:
	./gradlew ktlintCheck

format:
	./gradlew ktlintFormat

.PHONY: clean clean-all
clean:
	./gradlew clean

clean-all:
	./gradlew clean
	rm -rf build/
