#!/bin/bash

# Flutter starts simctl launch and its VM-service log reader concurrently.
# Release launch only after that reader's own stream delivers a real event.
# Use this shim for one Flutter invocation on SIMULATOR_ID, with a fresh
# IOS_XCRUN_BARRIER_DIR containing the compiled flutter-log-marker executable.

state_dir=${IOS_XCRUN_BARRIER_DIR:-}
simulator=${SIMULATOR_ID:-}
if [[ -z $state_dir || -z $simulator || $1 != simctl ]]; then
  exec /usr/bin/xcrun "$@"
fi
marker="__FLUTTER_LOG_STREAM_READY__${state_dir##*/}"

observe_stream() {
  /usr/bin/ruby -e '
    ready, marker = ARGV
    STDIN.binmode
    STDOUT.binmode
    STDOUT.sync = true
    message = /\A\s*"eventMessage"\s*:/
    marker_message = /\A\s*"eventMessage"\s*:\s*"#{Regexp.escape(marker)}"\s*,?\s*\z/
    pending = nil
    current = :outside
    kept = false
    open_record = lambda do
      STDOUT.write((kept ? ",{" : "[{") + pending)
      kept = true
      current = :forward
      pending = nil
    end

    # Hold only until eventMessage. A lone VM-service event must not wait
    # for the next record to supply a closing delimiter.
    STDIN.each_line do |line|
      if (start = /\A(?:\[\{|\},\{)(\r?\n)\z/.match(line))
        open_record.call if current == :pending
        STDOUT.write("}") if current == :forward
        pending = start[1]
        current = :pending
      elsif current != :outside && (finish = /\A\}(\]?)(\r?\n)?\z/.match(line))
        open_record.call if current == :pending
        if kept
          STDOUT.write("}") if current == :forward
          STDOUT.write(finish[1] + finish[2].to_s)
        elsif finish[1] == "]"
          STDOUT.write("[]" + finish[2].to_s)
        end
        current = :outside
        kept = false
      elsif current == :pending
        if marker_message.match?(line)
          File.write(ready, "") unless File.exist?(ready)
          pending = nil
          current = :discard
        else
          pending << line
          open_record.call if message.match?(line)
        end
      elsif current != :discard
        STDOUT.write(line)
      end
    end
    open_record.call if current == :pending
  ' "$state_dir/ready" "$marker"
}

await_subscription() {
  /usr/bin/ruby -rtimeout -e '
    dir, simulator, marker = ARGV
    ready = File.join(dir, "ready")
    emitter = File.join(dir, "flutter-log-marker")
    pid = nil
    begin
      Timeout.timeout(60) do
        # Another simulator command emits another event only if the last
        # command completed and the stream has not received one yet.
        until File.exist?(ready)
          pid = Process.spawn("/usr/bin/xcrun", "simctl", "spawn", simulator, emitter, marker, out: File::NULL)
          _, status = Process.wait2(pid)
          pid = nil
          abort "iOS log stream barrier: marker emitter failed (#{status})" unless status.success?
        end
      end
    rescue Timeout::Error
      abort "iOS log stream barrier: no live marker received within 60 seconds"
    ensure
      if pid
        begin
          Process.kill("KILL", pid)
        rescue Errno::ESRCH
        end
        begin
          Process.wait(pid)
        rescue Errno::ECHILD
        end
      end
    end
  ' "$state_dir" "$simulator" "$marker"
}

if [[ $2 == spawn && $3 == "$simulator" && $4 == log && $5 == stream ]]; then
  args=("$@")
  json=false
  predicate_index=
  for ((i = 5; i + 1 < $#; i++)); do
    case ${args[i]} in
      --style) [[ ${args[i+1]} == json ]] && json=true ;;
      --predicate) predicate_index=$((i + 1)) ;;
      *) continue ;;
    esac
    ((i++))
  done
  if [[ $json == true && -n $predicate_index ]]; then
    args[predicate_index]="(${args[predicate_index]}) OR eventMessage CONTAINS \"$marker\""
    exec /usr/bin/xcrun "${args[@]}" > >(observe_stream)
  fi
elif [[ $2 == launch && $3 == "$simulator" ]]; then
  await_subscription || exit "$?"
fi

exec /usr/bin/xcrun "$@"
