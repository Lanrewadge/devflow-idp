{{- define "workload.selector" -}}
app.kubernetes.io/name: {{ .Values.app }}
{{- end }}

{{- define "workload.labels" -}}
{{ include "workload.selector" . }}
app.kubernetes.io/part-of: {{ .Values.team }}
app.kubernetes.io/managed-by: devflow
devflow.io/environment: {{ .Values.environment }}
{{- end }}
