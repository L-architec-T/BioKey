#!/bin/sh
# UnlockCastSessionTest against the real pcbu_auth, in a private network with a single dummy card:
# nothing reaches the actual network and no firewall rule is needed.
# Usage: cast_tests.sh PATH/TO/pcbu_auth
# A running Gradle daemon would hold the cache lock: stop it first (./gradlew --stop).
set -e
BIOKEY_PCBU_AUTH=$(realpath "$1")
GRADLE_USER_HOME=${GRADLE_USER_HOME:-$HOME/.gradle} # Java takes the namespace's root for the user
ANDROID_USER_HOME=${ANDROID_USER_HOME:-$HOME/.android}
export BIOKEY_PCBU_AUTH GRADLE_USER_HOME ANDROID_USER_HOME
cd "$(dirname "$0")/../.."
exec unshare -rn sh -ec '
  ip link set lo up
  ip link add cast0 type dummy
  ip link set cast0 up multicast on
  ip addr add 192.168.77.4/24 brd + dev cast0
  ip route add 224.0.0.0/4 dev cast0
  exec ./gradlew --offline --no-daemon :core:test --rerun --tests "*UnlockCastSessionTest*"'
