# SendSpin TV Android Build Container
# Pre-warms SDK components for fast incremental builds
#
# Build: docker build -t sendspin-builder -f Dockerfile.builder .
# Use:   docker run --rm -v "$(pwd)":/project -v sendspin-gradle-cache:/root/.gradle -w /project sendspin-builder ./gradlew assembleDebug

FROM thyrlian/android-sdk:latest

# Accept licenses non-interactively
RUN yes | sdkmanager --licenses > /dev/null 2>&1 || true

# Install required SDK components (API 36 for SendSpin TV)
RUN sdkmanager \
    "platforms;android-36" \
    "build-tools;36.0.0" \
    "ndk;27.0.12077973" \
    "cmake;3.22.1"

WORKDIR /project

CMD ["echo", "Usage: docker run --rm -v $(pwd):/project -v sendspin-gradle-cache:/root/.gradle -w /project sendspin-builder ./gradlew assembleDebug"]
