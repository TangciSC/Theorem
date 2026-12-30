@rem
@rem Gradle 9.8.0 launcher for MoreScript
@rem Uses local installation at C:/Users/36301/.gradle/wrapper/dists/gradle-9.8.0
@rem NOTE: this script is custom and does NOT read gradle-wrapper.properties,
@rem       so a version bump must be applied in both places.
@rem
@rem Version requirement (corrected 2026-10):
@rem   build.gradle uses fabric-loom 1.18-SNAPSHOT (resolves to 1.18.2), which
@rem   declares org.gradle.plugin.api-version = 9.7.0. Pinning Gradle 9.5.0
@rem   made the build fail with:
@rem     No matching variant of net.fabricmc:fabric-loom:1.18.2 was found
@rem   Gradle 9.8.0 satisfies Loom 1.17.x / 1.18.x and Axiom 6.1.3.
@rem

@if "%DEBUG%"=="" @echo off
@rem ##########################################################################
@rem
@rem  Gradle startup script for Windows
@rem
@rem ##########################################################################

set DIRNAME=%~dp0
if "%DIRNAME%"=="" set DIRNAME=.
set APP_HOME=%DIRNAME%

set GRADLE_HOME=C:\Users\36301\.gradle\wrapper\dists\gradle-9.8.0

if exist "%GRADLE_HOME%\bin\gradle.bat" goto init

echo ERROR: Gradle not found at %GRADLE_HOME%
echo Please ensure Gradle 9.8.0 is installed at the expected location.
exit /b 1

:init
set DEFAULT_JVM_OPTS="-Xmx64m" "-Xms64m"

@rem Find java.exe
if defined JAVA_HOME goto findJavaFromJavaHome

set JAVA_EXE=java.exe
%JAVA_EXE% -version >NUL 2>&1
if %ERRORLEVEL% equ 0 goto execute

echo ERROR: JAVA_HOME is not set and no java command could be found in your PATH.
exit /b 1

:findJavaFromJavaHome
set JAVA_HOME=%JAVA_HOME:"=%
set JAVA_EXE=%JAVA_HOME%/bin/java.exe

if exist "%JAVA_EXE%" goto execute

echo ERROR: JAVA_HOME is set to an invalid directory: %JAVA_HOME%
exit /b 1

:execute
@rem Setup the command line
set CLASSPATH=

@rem Execute Gradle
"%GRADLE_HOME%\bin\gradle.bat" %*

:end
