{{- define "record-platform.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "record-platform.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- $name := default .Chart.Name .Values.nameOverride -}}
{{- if contains $name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- define "record-platform.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "record-platform.labels" -}}
helm.sh/chart: {{ include "record-platform.chart" . }}
{{ include "record-platform.selectorLabels" . }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{- define "record-platform.selectorLabels" -}}
app.kubernetes.io/name: {{ include "record-platform.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "record-platform.componentLabels" -}}
{{ include "record-platform.labels" .root }}
app.kubernetes.io/component: {{ .component }}
{{- end -}}

{{- define "record-platform.componentSelectorLabels" -}}
{{ include "record-platform.selectorLabels" .root }}
app.kubernetes.io/component: {{ .component }}
{{- end -}}

{{- define "record-platform.serviceAccountName" -}}
{{- if .Values.serviceAccount.create -}}
{{- default (include "record-platform.fullname" .) .Values.serviceAccount.name -}}
{{- else -}}
{{- default "default" .Values.serviceAccount.name -}}
{{- end -}}
{{- end -}}

{{- define "record-platform.image" -}}
{{- $tag := default .root.Values.global.imageTag .image.tag -}}
{{- printf "%s/%s:%s" .root.Values.global.imageRegistry .image.repository $tag -}}
{{- end -}}

{{- define "record-platform.secretName" -}}
{{- default (printf "%s-secrets" (include "record-platform.fullname" .)) .Values.secrets.existingSecret -}}
{{- end -}}
