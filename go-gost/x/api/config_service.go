package api

import (
	"fmt"

	"net/http"

	"errors"
	"strings"

	"github.com/gin-gonic/gin"
	"github.com/go-gost/x/config"
	"github.com/go-gost/x/config/servicestate"
	"github.com/go-gost/x/registry"
)

// swagger:parameters createServiceRequest
type createServiceRequest struct {
	// in: body
	Data config.ServiceConfig `json:"data"`
}

// successful operation.
// swagger:response createServiceResponse
type createServiceResponse struct {
	Data Response
}

// swagger:parameters createServicesRequest
type createServicesRequest struct {
	// in: body
	Data []config.ServiceConfig `json:"data"`
}

// successful operation.
// swagger:response createServicesResponse
type createServicesResponse struct {
	Data Response
}

func createService(ctx *gin.Context) {
	// swagger:route POST /config/services Service createServiceRequest
	//
	// Create a new service, the name of the service must be unique in service list.
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: createServiceResponse

	var req createServiceRequest
	if err := ctx.ShouldBindJSON(&req.Data); err != nil {
		writeError(ctx, NewError(http.StatusBadRequest, ErrCodeInvalid, "invalid service configuration"))
		return
	}
	finishServiceChange(ctx, servicestate.Change("create", []config.ServiceConfig{req.Data}, nil, false))
}

func createServices(ctx *gin.Context) {
	// swagger:route POST /config/services/batch Service createServicesRequest
	//
	// Create multiple services at once (transactional: all succeed or all fail).
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: createServicesResponse

	var req createServicesRequest
	if err := ctx.ShouldBindJSON(&req.Data); err != nil {
		writeError(ctx, NewError(http.StatusBadRequest, ErrCodeInvalid, "invalid service configuration"))
		return
	}
	finishServiceChange(ctx, servicestate.Change("create", req.Data, nil, false))
}

// swagger:parameters updateServiceRequest
type updateServiceRequest struct {
	// in: path
	// required: true
	Service string `uri:"service" json:"service"`
	// in: body
	Data config.ServiceConfig `json:"data"`
}

// successful operation.
// swagger:response updateServiceResponse
type updateServiceResponse struct {
	Data Response
}

// swagger:parameters updateServicesRequest
type updateServicesRequest struct {
	// in: body
	Data []config.ServiceConfig `json:"data"`
}

// successful operation.
// swagger:response updateServicesResponse
type updateServicesResponse struct {
	Data Response
}

func updateService(ctx *gin.Context) {
	// swagger:route PUT /config/services/{service} Service updateServiceRequest
	//
	// Update service by name, the service must already exist.
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: updateServiceResponse

	var req updateServiceRequest
	if err := ctx.ShouldBindJSON(&req.Data); err != nil {
		writeError(ctx, NewError(http.StatusBadRequest, ErrCodeInvalid, "invalid service configuration"))
		return
	}
	ctx.ShouldBindUri(&req)
	req.Data.Name = req.Service
	finishServiceChange(ctx, servicestate.Change("update", []config.ServiceConfig{req.Data}, nil, false))
}

func updateServices(ctx *gin.Context) {
	// swagger:route PUT /config/services/batch Service updateServicesRequest
	//
	// Update multiple services at once (transactional: all succeed or all fail).
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: updateServicesResponse

	var req updateServicesRequest
	if err := ctx.ShouldBindJSON(&req.Data); err != nil {
		writeError(ctx, NewError(http.StatusBadRequest, ErrCodeInvalid, "invalid service configuration"))
		return
	}
	finishServiceChange(ctx, servicestate.Change("update", req.Data, nil, false))
}

// swagger:parameters deleteServiceRequest
type deleteServiceRequest struct {
	// in: path
	// required: true
	Service string `uri:"service" json:"service"`
}

// successful operation.
// swagger:response deleteServiceResponse
type deleteServiceResponse struct {
	Data Response
}

// swagger:parameters deleteServicesRequest
type deleteServicesRequest struct {
	// in: body
	Services []string `json:"services"`
}

// successful operation.
// swagger:response deleteServicesResponse
type deleteServicesResponse struct {
	Data Response
}

func deleteService(ctx *gin.Context) {
	// swagger:route DELETE /config/services/{service} Service deleteServiceRequest
	//
	// Delete service by name.
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: deleteServiceResponse

	var req deleteServiceRequest

	ctx.ShouldBindUri(&req)
	finishServiceChange(ctx, servicestate.Change("delete", nil, []string{req.Service}, false))
}

func deleteServices(ctx *gin.Context) {
	// swagger:route DELETE /config/services/batch Service deleteServicesRequest
	//
	// Delete multiple services at once (transactional: all succeed or all fail).
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: deleteServicesResponse

	var req deleteServicesRequest
	if err := ctx.ShouldBindJSON(&req); err != nil {
		writeError(ctx, NewError(http.StatusBadRequest, ErrCodeInvalid, "invalid services list"))
		return
	}
	finishServiceChange(ctx, servicestate.Change("delete", nil, req.Services, false))
}

// swagger:parameters pauseServiceRequest
type pauseServiceRequest struct {
	// in: path
	// required: true
	Service string `uri:"service" json:"service"`
}

// successful operation.
// swagger:response pauseServiceResponse
type pauseServiceResponse struct {
	Data Response
}

// swagger:parameters resumeServiceRequest
type resumeServiceRequest struct {
	// in: path
	// required: true
	Service string `uri:"service" json:"service"`
}

// successful operation.
// swagger:response resumeServiceResponse
type resumeServiceResponse struct {
	Data Response
}

func pauseService(ctx *gin.Context) {
	// swagger:route POST /config/services/{service}/pause Service pauseServiceRequest
	//
	// Pause service by name, the service will be stopped but configuration remains.
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: pauseServiceResponse

	var req pauseServiceRequest

	ctx.ShouldBindUri(&req)
	finishServiceChange(ctx, servicestate.Change("pause", nil, []string{req.Service}, false))
}

func resumeService(ctx *gin.Context) {
	// swagger:route POST /config/services/{service}/resume Service resumeServiceRequest
	//
	// Resume paused service by name.
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: resumeServiceResponse

	var req resumeServiceRequest

	ctx.ShouldBindUri(&req)
	finishServiceChange(ctx, servicestate.Change("resume", nil, []string{req.Service}, false))
}

// swagger:parameters getServiceStatusRequest
type getServiceStatusRequest struct {
	// in: path
	// required: true
	Service string `uri:"service" json:"service"`
}

// successful operation.
// swagger:response getServiceStatusResponse
type getServiceStatusResponse struct {
	Data ServiceStatusInfo
}

type ServiceStatusInfo struct {
	Name   string `json:"name"`
	Status string `json:"status"` // running, paused, stopped
	Paused bool   `json:"paused"`
}

func getServiceStatus(ctx *gin.Context) {
	// swagger:route GET /config/services/{service}/status Service getServiceStatusRequest
	//
	// Get service status by name.
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: getServiceStatusResponse

	var req getServiceStatusRequest
	ctx.ShouldBindUri(&req)

	name := strings.TrimSpace(req.Service)

	status := "running"
	paused := false
	if registry.ServiceRegistry().Get(name) == nil {
		status = ""
		for _, c := range config.Global().Services {
			if c != nil && c.Name == name {
				status = "stopped"
				if c.Metadata["paused"] == true {
					paused = true
					status = "paused"
				}
				break
			}
		}
		if status == "" {
			writeError(ctx, NewError(http.StatusBadRequest, ErrCodeNotFound, fmt.Sprintf("service %s not found", name)))
			return
		}
	}

	ctx.JSON(http.StatusOK, getServiceStatusResponse{
		Data: ServiceStatusInfo{
			Name:   name,
			Status: status,
			Paused: paused,
		},
	})
}

func finishServiceChange(ctx *gin.Context, err error) {
	if err == nil {
		ctx.JSON(http.StatusOK, Response{Msg: "OK"})
		return
	}
	switch {
	case errors.Is(err, servicestate.ErrInvalid):
		writeError(ctx, NewError(http.StatusBadRequest, ErrCodeInvalid, err.Error()))
	case errors.Is(err, servicestate.ErrExists):
		writeError(ctx, NewError(http.StatusBadRequest, ErrCodeDup, err.Error()))
	case errors.Is(err, servicestate.ErrMissing):
		writeError(ctx, NewError(http.StatusBadRequest, ErrCodeNotFound, err.Error()))
	default:
		writeError(ctx, NewError(http.StatusInternalServerError, ErrCodeFailed, err.Error()))
	}
}

// swagger:parameters pauseServicesRequest
type pauseServicesRequest struct {
	// in: body
	Services []string `json:"services"`
}

// successful operation.
// swagger:response pauseServicesResponse
type pauseServicesResponse struct {
	Data Response
}

// swagger:parameters resumeServicesRequest
type resumeServicesRequest struct {
	// in: body
	Services []string `json:"services"`
}

// successful operation.
// swagger:response resumeServicesResponse
type resumeServicesResponse struct {
	Data Response
}

func pauseServices(ctx *gin.Context) {
	// swagger:route POST /config/services/batch/pause Service pauseServicesRequest
	//
	// Pause multiple services at once (transactional: all succeed or all fail).
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: pauseServicesResponse

	var req pauseServicesRequest
	if err := ctx.ShouldBindJSON(&req); err != nil {
		writeError(ctx, NewError(http.StatusBadRequest, ErrCodeInvalid, "invalid services list"))
		return
	}
	finishServiceChange(ctx, servicestate.Change("pause", nil, req.Services, false))
}

func resumeServices(ctx *gin.Context) {
	// swagger:route POST /config/services/batch/resume Service resumeServicesRequest
	//
	// Resume multiple paused services at once (transactional: all succeed or all fail).
	//
	//     Security:
	//       basicAuth: []
	//
	//     Responses:
	//       200: resumeServicesResponse

	var req resumeServicesRequest
	if err := ctx.ShouldBindJSON(&req); err != nil {
		writeError(ctx, NewError(http.StatusBadRequest, ErrCodeInvalid, "invalid services list"))
		return
	}
	finishServiceChange(ctx, servicestate.Change("resume", nil, req.Services, false))
}
